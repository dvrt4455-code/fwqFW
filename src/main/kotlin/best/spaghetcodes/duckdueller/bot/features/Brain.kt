package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import net.minecraft.entity.player.EntityPlayer

/**
 * The one place that decides what the bot is doing. Every tick it looks at the whole situation once and picks a
 * single plan; everything else only carries that plan out. (Before this, six different parts each decided rod or
 * sword, push or back off on their own, and kept contradicting each other: a sword pulled out that wasn't allowed to
 * swing, a rod cancelled right before the throw, random charges.)
 *
 * In order, first match wins:
 *  ATTACK       we have an advantage: our rod opened this fight, a rod hit we can still use, a real opening
 *               (standing still, using an item, knocked back by us...), or a big health lead. Go in, swing, combo.
 *  COMBO_BREAK  they are comboing us and their knockback has put us outside our own reach: rod them right now
 *               (for about half a second their next hit can't hurt us, so there is time).
 *  ROD_FIRST    they are about to be in reach (or are) and the rod can go out right now: throw it before the sword.
 *  DEFEND       they are about to be in reach, no advantage, and the rod can't go out yet: sword out, strafe,
 *               swing only when they are in our reach. Never walk into them.
 *  ROD          everything else: passive. Keep rod distance (back away when they come closer), strafe, and throw
 *               the rod every time it is ready.
 *  MELEE        no rod in the hotbar at all (other modes): plain sword fighting.
 */
object Brain {
    enum class Plan { ATTACK, COMBO_BREAK, ROD_FIRST, DEFEND, ROD, MELEE }

    @Volatile var plan = Plan.ROD
    @Volatile var why = ""
    @Volatile var since = 0L
    private var lastLogged: Plan? = null

    fun reset() {
        plan = Plan.ROD
        why = ""
        since = 0L
        lastLogged = null
    }

    /** a plan that has the rod as its main tool */
    fun rodding(): Boolean = plan == Plan.ROD || plan == Plan.ROD_FIRST || plan == Plan.COMBO_BREAK

    /** why we have the advantage right now, or null if we don't */
    fun advantage(d: Float): String? {
        if (Tactics.rodAdvantageLive(d)) return "rod hit landed"
        if (Tactics.openingNow()) return "opening: ${Tactics.openingWhy}"
        if (Tactics.openedWithRod) return "our rod opened this fight"
        if (Tactics.bigHpLead() && d < 6f) return "big health lead"
        return null
    }

    /** the rod could be thrown right now (no hook out, no cast going, not on the knockback tick) */
    private fun rodReadyNow(me: EntityPlayer): Boolean {
        if (me.fishEntity != null || Mouse.rodAiming || Mouse.isUsingProjectile() || Mouse.rClickDown) return false
        if (System.currentTimeMillis() - Adaptive.lastRodCast < 350) return false
        return me.hurtTime <= 5
    }

    private fun comboBreak(me: EntityPlayer, d: Float): Boolean {
        val now = System.currentTimeMillis()
        if (Tactics.opponentComboNow < 1 || now - Tactics.lastHitTaken > 1200) return false
        if (d <= Tactics.ourReach() + 0.2f || d > 8f) return false
        // chasing us down fast: if they'd be in reach before the rod lands, it isn't a combo breaker, it's a free
        // hit for them (the bot stands there holding the rod). then DEFEND: sword, meet them sprinting
        val approach = OpponentModel.approachSpeed()
        if (approach > 0.12 && d > Tactics.theirReach()) {
            val throwTicks = 2.0 + Tactics.pingTicks() * 0.5 + d / 1.3
            if ((d - Tactics.theirReach()) / approach < throwTicks) return false
        }
        return rodReadyNow(me)
    }

    fun decide(me: EntityPlayer, opp: EntityPlayer, d: Float): Plan {
        val hasRod = Inventory.countHotbar("rod") > 0
        val adv = advantage(d)
        // they are about to be in reach: their own approach (and ping) decides "about to", see swordNeededNow
        val threat = Tactics.swordNeededNow(me, d) || Tactics.underAttack(d)
        // a throw being set up right now finishes (only a hit on us this very moment, or an advantage, cancels it)
        val throwing = Mouse.rodAiming && me.hurtTime < 8
        var w: String
        val p = when {
            !hasRod -> { w = "no rod"; Plan.MELEE }
            adv != null -> { w = adv; Plan.ATTACK }
            throwing && (plan == Plan.ROD_FIRST || plan == Plan.COMBO_BREAK) -> { w = why; plan }
            throwing && threat -> { w = "throw in progress as they come in"; Plan.ROD_FIRST }
            comboBreak(me, d) -> { w = "knocked out of our reach while they combo us"; Plan.COMBO_BREAK }
            threat && Tactics.closeRodReady(me, d) -> { w = "they are coming into reach: rod first"; Plan.ROD_FIRST }
            threat -> { w = "in their reach, no advantage, rod not ready"; Plan.DEFEND }
            else -> { w = if (Tactics.behindOnHp()) "no advantage, behind on health" else "no advantage yet"; Plan.ROD }
        }
        if (p != plan) since = System.currentTimeMillis()
        plan = p
        why = w
        if (p != lastLogged) {
            lastLogged = p
            DebugLog.event("PLAN -> $p ($w) at ${"%.2f".format(d)}")
        }
        return p
    }
}
