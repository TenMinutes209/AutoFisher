package com.autofishing.automation

import com.autofishing.vision.FrameObservation
import com.autofishing.vision.Params

object States {
    const val INITIALIZING = "INITIALIZING"
    const val CALIBRATING = "CALIBRATING"
    const val IDLE = "IDLE"
    const val SETTING_MULTIPLIER = "SETTING_MULTIPLIER"
    const val CASTING = "CASTING"
    const val WAITING_FOR_BITE = "WAITING_FOR_BITE"
    const val BITE_DETECTED = "BITE_DETECTED"
    const val HOOKING = "HOOKING"
    const val REELING = "REELING"
    const val WAITING_FOR_REEL_FEEDBACK = "WAITING_FOR_REEL_FEEDBACK"
    const val ITEM_REWARD = "ITEM_REWARD"
    const val FISH_REWARD = "FISH_REWARD"
    const val SETTLING = "SETTLING"
    const val RECOVERING = "RECOVERING"
    const val PAUSED = "PAUSED"
    const val ERROR = "ERROR"
}

data class ClickAction(
    val t: Double, val kind: String, val x: Int, val y: Int, val reason: String, val state: String,
    val roundId: Int = 0, val predX: Double = 0.0, val zoneL: Int = 0, val zoneR: Int = 0
)

data class FsmEvent(val t: Double, val kind: String, val fields: Map<String, Any> = emptyMap())

/** Statistics counters of the FSM (mirrors afcore.FishingStateMachine.stats). */
class FishingStats {
    var casts = 0
    var hooks = 0
    var itemRewards = 0
    var fishRewards = 0
    var reelClicks = 0
    var reelSuccess = 0
    var reelUnconfirmed = 0
    var recoveries = 0
    var rewardCloses = 0
}

/**
 * Mirrors afcore.FishingStateMachine. Pure logic, no I/O: the controller feeds one
 * FrameObservation per processed frame and executes the returned ClickActions.
 */
class FishingStateMachine(private val p: Params, private val W: Int, private val H: Int) {
    private val sx = W / 1080.0
    private val sy = H / 2400.0

    var state: String = States.INITIALIZING; private set
    var stateSince: Double = 0.0; private set
    var prevState: String = States.INITIALIZING; private set
    var conf: Float = 0f; private set
    var paused: Boolean = false; private set
    var errorReason: String = ""; private set

    private var idleStreak = 0
    private var rewardStreak = 0
    private var settleStreak = 0
    private var castClickT = -1e9
    private var hookClickT = -1e9
    private var rewardClickT = -1e9
    private var rewardAttempts = 0
    private var hookBranchT = -1e9
    private var reelSeen = false
    private var lastReelActionT = -1e9
    private var recoveringSince = -1e9
    private var recoverAttempts = 0

    // optional multiplier handling (disabled by default; "倍率这块先不用管")
    var multiplierCheckEnabled = false
    var targetMultiplier: Int = p.i("defaultTargetMultiplier", 5)
    private var multClicks = 0
    private var multLastClickT = -1e9
    private val multVisited = ArrayList<Int>()

    val reel = ReelRoundManager(p, W, H)
    val stats = FishingStats()
    val events = ArrayList<FsmEvent>()
    val clickLog = ArrayList<ClickAction>()
    private var lastClickAnyT = -1e9
    private var reelEvCursor = 0
    var virtualClicks = false
    var observeOnly = false

    // thresholds
    private val idleConfirmFrames = p.i("stateMachine.idleConfirmFrames", 3)
    private val rewardConfirmFrames = p.i("stateMachine.rewardConfirmFrames", 2)
    private val settleConfirmFrames = p.i("stateMachine.settleConfirmFrames", 2)
    private val castTimeoutMs = p.d("stateMachine.castTimeoutMs", 3500.0)
    private val waitTimeoutMs = p.d("stateMachine.waitTimeoutMs", 60000.0)
    private val hookTimeoutMs = p.d("stateMachine.hookTimeoutMs", 3500.0)
    private val reelMissingBarTimeoutMs = p.d("stateMachine.reelMissingBarTimeoutMs", 1200.0)
    private val rewardCloseRetryMs = p.d("stateMachine.rewardCloseRetryMs", 1800.0)
    private val maxRewardCloseAttempts = p.i("stateMachine.maxRewardCloseAttempts", 3)
    private val multiplierStepWaitMs = p.d("stateMachine.multiplierStepWaitMs", 900.0)
    // Match the Python reference FSM (tools/afcore.py): 0.25 button confidence and
    // median V >= 150 for the "bright screen" gate.
    private val btnMinConf = 0.25f
    private val medVMin = 150.0f

    private fun emit(t: Double, kind: String, vararg fields: Pair<String, Any>) {
        events.add(FsmEvent(t, kind, mapOf("t" to t, "kind" to kind) + fields))
    }

    private fun goto(t: Double, st: String, confV: Float = 0f, vararg fields: Pair<String, Any>) {
        if (st != state) {
            // The bounded recovery-attempt counter applies only to CONSECUTIVE time spent in
            // RECOVERING without recognizing anything; each fresh entry restarts it, and
            // leaving RECOVERING for a known state clears it.
            if (st == States.RECOVERING) {
                recoverAttempts = 0
                recoveringSince = t
            } else if (state == States.RECOVERING && st != States.PAUSED && st != States.ERROR) {
                recoverAttempts = 0
            }
            prevState = state
            emit(t, "state", "from_state" to prevState, "to_state" to st, *fields)
            state = st
            stateSince = t
            conf = confV
        }
    }

    fun pause(t: Double, reason: String = "user") {
        if (!paused) {
            paused = true
            emit(t, "pause", "reason" to reason, "state" to state)
            goto(t, States.PAUSED, 0f, "reason" to reason)
        }
    }

    fun resume(t: Double, resumeState: String? = null) {
        if (paused) {
            paused = false
            val st = resumeState ?: States.RECOVERING
            emit(t, "resume", "to_state" to st)
            goto(t, st)
            recoveringSince = t
        }
        if (state == States.ERROR) recoverFromError(t)
    }

    /** User-requested recovery from a terminal ERROR state: restart visual re-detection. */
    fun recoverFromError(t: Double) {
        if (state == States.ERROR) {
            paused = false
            errorReason = ""
            recoverAttempts = 0
            idleStreak = 0; rewardStreak = 0; settleStreak = 0
            emit(t, "resume", "to_state" to States.RECOVERING)
            state = States.RECOVERING
            prevState = States.ERROR
            stateSince = t
            recoveringSince = t
        }
    }

    private fun click(t: Double, kind: String, reason: String, roundId: Int = 0, predX: Double = 0.0,
                      zoneL: Int = 0, zoneR: Int = 0): ClickAction {
        val (bx, by) = buttonCenter()
        val (x, y) = if (kind == "reward_close") safeBlankPoint() else Pair(bx, by)
        val a = ClickAction(t, kind, x, y, reason, state, roundId, predX, zoneL, zoneR)
        clickLog.add(a)
        lastClickAnyT = t
        emit(t, "click", "click_kind" to kind, "reason" to reason, "x" to x, "y" to y)
        return a
    }

    private fun buttonCenter(): Pair<Int, Int> =
        Pair(Math.round(p.d("layout.buttonCenterX", 0.5) * W).toInt(), Math.round(p.d("layout.buttonCenterY", 0.855) * H).toInt())

    private fun safeBlankPoint(): Pair<Int, Int> =
        Pair(Math.round(p.d("layout.safeTapX", 0.72) * W).toInt(), Math.round(p.d("layout.safeTapY", 0.89) * H).toInt())

    private fun accountReel() {
        val evs = reel.events
        while (reelEvCursor < evs.size) {
            val e = evs[reelEvCursor]; reelEvCursor++
            when (e.kind) {
                "feedback" -> stats.reelSuccess++
                "round_unconfirmed" -> stats.reelUnconfirmed++
            }
        }
    }

    /** Process one frame observation; returns the click actions to execute. */
    fun onFrame(o: FrameObservation): List<ClickAction> {
        val actions = ArrayList<ClickAction>(1)
        val t = o.t
        if (state == States.INITIALIZING) goto(t, States.CALIBRATING)
        if (state == States.CALIBRATING) {
            goto(t, States.RECOVERING, 0.5f)
            recoveringSince = t
        }
        if (paused || state == States.ERROR) return actions
        reel.virtualClicks = virtualClicks
        accountReel()
        val st = state

        // ================= SETTLING =================
        if (st == States.SETTLING) {
            val greenOk = o.btnState == "green" && o.btnConf >= btnMinConf && !o.itemReward && !o.fishReward &&
                !o.bar && !o.prompt && o.medV >= medVMin
            settleStreak = if (greenOk) settleStreak + 1 else 0
            conf = minOf(1f, settleStreak.toFloat() / Math.max(1, settleConfirmFrames))
            if (settleStreak >= settleConfirmFrames) {
                settleStreak = 0
                reel.resetRoundForNewGame()
                goto(t, States.IDLE, 1f)
                return actions
            }
            if ((o.itemReward || o.fishReward) && !virtualClicks) {
                if (t - rewardClickT >= rewardCloseRetryMs / 1000.0) {
                    if (rewardAttempts < maxRewardCloseAttempts) {
                        rewardAttempts++
                        rewardClickT = t
                        actions.add(click(t, "reward_close", "reward_still_visible"))
                    } else {
                        stats.recoveries++
                        goto(t, States.RECOVERING, 0f, "reason" to "reward_not_closed")
                        recoveringSince = t
                    }
                }
            } else if (o.bar || o.prompt || o.btnState == "grey") {
                goto(t, States.RECOVERING, 0f, "reason" to "settle_interrupted")
                recoveringSince = t
            } else if (t - stateSince > 4.0) {
                stats.recoveries++
                goto(t, States.RECOVERING, 0f, "reason" to "settle_timeout")
                recoveringSince = t
            }
            return actions
        }

        // ================= RECOVERING =================
        if (st == States.RECOVERING) {
            conf = 0.5f
            if (o.itemReward || o.fishReward) {
                rewardAttempts = 0
                goto(t, if (o.fishReward) States.FISH_REWARD else States.ITEM_REWARD, 0.8f)
                return actions
            }
            if (o.prompt && o.promptConf >= 0.55f) { goto(t, States.BITE_DETECTED, o.promptConf); return actions }
            if (o.bar) { goto(t, States.REELING, 0.7f); return actions }
            if (o.btnState == "grey") { goto(t, States.WAITING_FOR_BITE, o.btnConf); return actions }
            if (o.btnState == "green" && o.btnConf >= btnMinConf && o.medV >= medVMin) {
                idleStreak++
                if (idleStreak >= idleConfirmFrames) {
                    idleStreak = 0
                    reel.resetRoundForNewGame()
                    goto(t, States.IDLE, 1f)
                }
                return actions
            }
            idleStreak = 0
            if (t - recoveringSince > 2.5) {
                recoverAttempts++
                recoveringSince = t
                if (recoverAttempts > 3) {
                    stats.recoveries++
                    goto(t, States.ERROR, 0f, "reason" to "recover_failed")
                    errorReason = "recover_failed"
                }
            }
            return actions
        }

        // ================= IDLE =================
        if (st == States.IDLE) {
            val ok = o.btnState == "green" && o.btnConf >= btnMinConf && !o.itemReward && !o.fishReward &&
                !o.bar && !o.prompt && o.medV >= medVMin
            idleStreak = if (ok) idleStreak + 1 else 0
            conf = minOf(1f, idleStreak.toFloat() / Math.max(1, idleConfirmFrames))
            if (o.itemReward || o.fishReward) {
                idleStreak = 0; rewardAttempts = 0
                goto(t, if (o.fishReward) States.FISH_REWARD else States.ITEM_REWARD, 0.8f)
                return actions
            }
            if (idleStreak >= idleConfirmFrames) {
                idleStreak = 0
                val curMult = o.multiplier
                if (multiplierCheckEnabled && curMult != null && curMult != targetMultiplier) {
                    multVisited.clear(); multVisited.add(curMult); multClicks = 0
                    goto(t, States.SETTING_MULTIPLIER, 1f, "current" to curMult)
                    return actions
                }
                stats.casts++
                castClickT = t
                actions.add(click(t, "rod", "idle_cast"))
                goto(t, States.CASTING, 1f)
            } else if (o.bar) {
                goto(t, States.REELING, 0.7f)
            }
            return actions
        }

        // ================= SETTING_MULTIPLIER (optional; target check disabled by default) =================
        if (st == States.SETTING_MULTIPLIER) {
            val wait = multiplierStepWaitMs / 1000.0
            if (t - stateSince < wait || t - multLastClickT < wait) return actions
            val m = o.multiplier
            if (m != null) {
                if (m == targetMultiplier) { goto(t, States.IDLE, 1f); return actions }
                if (multVisited.contains(m) && multVisited.size >= 2) {
                    emit(t, "multiplier_cycle")
                    pause(t, "multiplier_not_found")
                    return actions
                }
                if (!multVisited.contains(m)) multVisited.add(m)
                if (multClicks >= 12) { pause(t, "multiplier_give_up"); return actions }
                multClicks++
                multLastClickT = t
                val x = Math.round(p.d("layout.multiplierCenterX", 0.68) * W).toInt()
                val y = Math.round(p.d("layout.multiplierCenterY", 0.82) * H).toInt()
                val a = ClickAction(t, "multiplier", x, y, "multiplier_next", st)
                clickLog.add(a)
                emit(t, "click", "click_kind" to "multiplier", "reason" to "multiplier_next")
                actions.add(a)
            }
            return actions
        }

        // ================= CASTING =================
        if (st == States.CASTING) {
            if (o.itemReward) { rewardAttempts = 0; goto(t, States.ITEM_REWARD, if (o.itemConf > 0) o.itemConf else 0.8f); return actions }
            if (o.fishReward) { stats.fishRewards++; rewardAttempts = 0; goto(t, States.FISH_REWARD, if (o.fishConf > 0) o.fishConf else 0.8f); return actions }
            if (o.btnState == "grey" && o.btnConf >= btnMinConf) { goto(t, States.WAITING_FOR_BITE, o.btnConf); return actions }
            if (o.prompt && o.promptConf >= 0.55f) { goto(t, States.BITE_DETECTED, o.promptConf); return actions }
            if (t - castClickT > castTimeoutMs / 1000.0) {
                stats.recoveries++
                goto(t, States.RECOVERING, 0f, "reason" to "cast_timeout")
                recoveringSince = t
            }
            return actions
        }

        // ================= WAITING_FOR_BITE =================
        if (st == States.WAITING_FOR_BITE) {
            // The reward panel can appear directly without a visible bite prompt (e.g. quick
            // catch / already-hooked fish); handle it immediately instead of waiting for timeout.
            if (o.itemReward) { rewardAttempts = 0; goto(t, States.ITEM_REWARD, if (o.itemConf > 0) o.itemConf else 0.8f); return actions }
            if (o.fishReward) { stats.fishRewards++; rewardAttempts = 0; goto(t, States.FISH_REWARD, if (o.fishConf > 0) o.fishConf else 0.8f); return actions }
            if (o.prompt && o.promptConf >= 0.55f) { goto(t, States.BITE_DETECTED, o.promptConf); return actions }
            if (o.bar) { goto(t, States.REELING, 0.7f); return actions }
            if (o.btnState == "green" && o.btnConf >= btnMinConf) {
                idleStreak++
                if (idleStreak >= idleConfirmFrames * 2) { idleStreak = 0; goto(t, States.IDLE, 0.8f) }
                return actions
            }
            idleStreak = 0
            if (t - stateSince > waitTimeoutMs / 1000.0) {
                stats.recoveries++
                goto(t, States.RECOVERING, 0f, "reason" to "wait_timeout")
                recoveringSince = t
            }
            return actions
        }

        // ================= BITE_DETECTED =================
        if (st == States.BITE_DETECTED) {
            if (!o.prompt && t - stateSince < 0.04) { goto(t, States.WAITING_FOR_BITE, 0f, "reason" to "prompt_lost"); return actions }
            stats.hooks++
            hookClickT = t
            hookBranchT = t
            actions.add(click(t, "hook", "bite_prompt"))
            goto(t, States.HOOKING, o.promptConf)
            return actions
        }

        // ================= HOOKING =================
        if (st == States.HOOKING) {
            conf = 0.5f
            if (o.itemReward) { rewardAttempts = 0; goto(t, States.ITEM_REWARD, if (o.itemConf > 0) o.itemConf else 0.8f); return actions }
            if (o.bar && o.btnState == "purple") { reel.beginGame(); reelSeen = true; goto(t, States.REELING, 0.9f); return actions }
            if (o.fishReward) { stats.fishRewards++; rewardAttempts = 0; goto(t, States.FISH_REWARD, if (o.fishConf > 0) o.fishConf else 0.8f); return actions }
            if (o.prompt && o.promptConf >= 0.55f) return actions
            if (o.btnState == "green" && o.btnConf >= btnMinConf && o.medV >= medVMin) { goto(t, States.IDLE, 0.6f); return actions }
            if (t - hookBranchT > hookTimeoutMs / 1000.0) {
                stats.recoveries++
                goto(t, States.RECOVERING, 0f, "reason" to "hook_timeout")
                recoveringSince = t
            }
            return actions
        }

        // ================= REELING / WAITING_FOR_REEL_FEEDBACK =================
        if (st == States.REELING || st == States.WAITING_FOR_REEL_FEEDBACK) {
            if (o.itemReward) {
                reelSeen = false; reel.endGame(); accountReel(); rewardAttempts = 0
                goto(t, States.ITEM_REWARD, if (o.itemConf > 0) o.itemConf else 0.8f)
                return actions
            }
            if (o.fishReward) {
                reelSeen = false; reel.endGame(); accountReel(); stats.fishRewards++; rewardAttempts = 0
                goto(t, States.FISH_REWARD, if (o.fishConf > 0) o.fishConf else 0.8f)
                return actions
            }
            if (o.bar) {
                reelSeen = true
                val rf = ReelFrame(t, true, o.barLeft, o.barRight, o.floatFound, o.floatX.toDouble(), o.floatConf.toDouble(),
                    o.yellowOk, o.yl, o.yr, o.yconf.toDouble(), o.flash.toDouble(), o.effectText)
                val acts = reel.onFrame(rf)
                accountReel()
                for (a in acts) {
                    stats.reelClicks++
                    actions.add(click(t, "reel", "predicted_hit", a.round, a.predX, a.zoneL, a.zoneR))
                }
                if (reel.round.clickPending) {
                    if (state != States.WAITING_FOR_REEL_FEEDBACK) goto(t, States.WAITING_FOR_REEL_FEEDBACK, 0.9f)
                } else if (state != States.REELING) goto(t, States.REELING, 0.9f)
                return actions
            }
            // bar not present
            reel.onFrame(ReelFrame(t, false, flash = o.flash.toDouble(), effectText = o.effectText))
            accountReel()
            if (o.btnState == "green" && o.btnConf >= btnMinConf && o.medV >= medVMin) {
                reelSeen = false; reel.endGame(); accountReel(); goto(t, States.IDLE, 0.6f); return actions
            }
            if (reelSeen) {
                if (t - reel.lastBarSeenT > reelMissingBarTimeoutMs / 1000.0) {
                    reelSeen = false; reel.endGame(); accountReel(); stats.recoveries++
                    goto(t, States.RECOVERING, 0f, "reason" to "reel_bar_missing")
                    recoveringSince = t
                }
            } else if (t - stateSince > 1.5) {
                goto(t, States.RECOVERING, 0f, "reason" to "reel_timeout")
                recoveringSince = t
            }
            return actions
        }

        // ================= ITEM_REWARD =================
        if (st == States.ITEM_REWARD) {
            rewardStreak = if (o.itemReward) rewardStreak + 1 else 0
            conf = minOf(1f, rewardStreak.toFloat() / Math.max(1, rewardConfirmFrames))
            if (rewardStreak >= rewardConfirmFrames && t - rewardClickT > 0.25) {
                rewardStreak = 0; stats.itemRewards++; stats.rewardCloses++; rewardClickT = t; rewardAttempts = 0
                actions.add(click(t, "reward_close", "item_reward"))
                goto(t, States.SETTLING, 1f)
                return actions
            }
            if (!o.itemReward && o.btnState == "green" && o.btnConf >= btnMinConf && o.medV >= medVMin) {
                rewardStreak = 0; goto(t, States.IDLE, 0.6f)
            } else if (!o.itemReward && rewardStreak == 0 && t - stateSince > 1.2 && !o.fishReward) {
                goto(t, States.SETTLING, 0f, "reason" to "reward_vanished")
            } else if (o.fishReward) {
                goto(t, States.FISH_REWARD, o.fishConf)
            }
            return actions
        }

        // ================= FISH_REWARD =================
        if (st == States.FISH_REWARD) {
            rewardStreak = if (o.fishReward) rewardStreak + 1 else 0
            conf = minOf(1f, rewardStreak.toFloat() / Math.max(1, rewardConfirmFrames))
            if (rewardStreak >= rewardConfirmFrames && t - rewardClickT > 0.25) {
                rewardStreak = 0; stats.rewardCloses++; rewardClickT = t; rewardAttempts = 0
                actions.add(click(t, "reward_close", "fish_reward"))
                goto(t, States.SETTLING, 1f)
                return actions
            }
            if (!o.fishReward && o.btnState == "green" && o.btnConf >= btnMinConf && o.medV >= medVMin) {
                rewardStreak = 0; goto(t, States.IDLE, 0.6f)
            } else if (!o.fishReward && rewardStreak == 0 && t - stateSince > 1.2 && !o.itemReward) {
                goto(t, States.SETTLING, 0f, "reason" to "reward_vanished")
            } else if (o.itemReward) {
                goto(t, States.ITEM_REWARD, o.itemConf)
            }
            return actions
        }
        return actions
    }
}
