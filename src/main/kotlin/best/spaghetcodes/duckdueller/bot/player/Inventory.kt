package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog

object Inventory {

    /**
     * Sets the players current item to the item passed
     */
    // when the held item last went from the rod to something else (that is what makes the server drop a hook), and
    // when the rod was last selected. used to make sure a cast never lands while an old hook is still out
    @Volatile var lastLeftRodAt = 0L
    @Volatile var lastSelectedRodAt = 0L

    fun setInvItem(item: String): Boolean {
        val _item = item.lowercase()
        // never switch off the rod while our hook may still be flying on the server (that deletes it): whatever part
        // of the bot asks. only a hit on us overrides it (then the sword matters more than the hook)
        val p = DuckDueller.mc.thePlayer
        // no item switch in the first 3 ticks of a knockback: like a swing then, it is what the server lags us back
        // for (logs: lag backs one ping after a switch / cast on the knockback tick). a tick later is fine
        if (p != null && p.hurtTime >= 8) return false
        if (p != null && _item.contains("sword") && Mouse.rodAiming && p.hurtTime == 0 &&
            System.currentTimeMillis() - best.spaghetcodes.duckdueller.bot.features.Adaptive.lastRodCast > 300) {
            return false // a cast is being set up right now: whoever wants the sword waits for it (or aborts it)
        }
        if (p != null && !_item.contains("rod") && p.heldItem?.unlocalizedName?.lowercase()?.contains("rod") == true &&
            best.spaghetcodes.duckdueller.bot.features.Tactics.hookProtected() && p.hurtTime == 0) {
            return false
        }
        // a held block key would use the next item the moment it is selected (casting the rod, drawing the bow)
        if (!_item.contains("sword")) Mouse.setBlocking(false)
        // selecting the rod with the use key still held would reel a hook that is out (that costs durability)
        if (_item.contains("rod") && Mouse.rClickDown) Mouse.rClickUp()
        if (DuckDueller.mc.thePlayer != null && DuckDueller.mc.thePlayer.inventory != null) {
            for (i in 0..8) {
                val stack = DuckDueller.mc.thePlayer.inventory.getStackInSlot(i)
                if (stack != null && stack.unlocalizedName.lowercase().contains(_item)) {
                    val inv = DuckDueller.mc.thePlayer.inventory
                    if (inv.currentItem != i) {
                        DebugLog.event("switch to slot $i ($_item)")
                        val wasRod = inv.getCurrentItem()?.unlocalizedName?.lowercase()?.contains("rod") == true
                        if (wasRod && !_item.contains("rod")) lastLeftRodAt = System.currentTimeMillis()
                        if (!wasRod && _item.contains("rod")) lastSelectedRodAt = System.currentTimeMillis()
                    }
                    inv.currentItem = i
                    // switching to anything but the rod or the bow ends any rod / bow aiming: the flags used to stay
                    // on for up to half a second with the sword in hand (aiming up for a hook, not swinging)
                    if (_item.contains("sword") && (Mouse.rodAiming || Mouse.isUsingProjectile())) {
                        Mouse.rodAiming = false
                        Mouse.setUsingProjectile(false)
                        Mouse.rodPreAim = false
                        // a cast that hadn't gone out yet is cancelled with it (it would come back and throw blind)
                        if (System.currentTimeMillis() - best.spaghetcodes.duckdueller.bot.features.Adaptive.lastRodCast > 300) {
                            best.spaghetcodes.duckdueller.bot.features.Adaptive.nextRodSeq()
                        }
                    }
                    return true
                }
            }
        }
        return false
    }

    /**
     * Set the current inventory item (by itemDamage, use for potions etc)
     */
    fun setInvItemByDamage(itemDamage: Int): Boolean {
        Mouse.setBlocking(false)
        if (DuckDueller.mc.thePlayer != null && DuckDueller.mc.thePlayer.inventory != null) {
            for (i in 0..8) {
                val stack = DuckDueller.mc.thePlayer.inventory.getStackInSlot(i)
                if (stack != null && stack.itemDamage == itemDamage) {
                    DuckDueller.mc.thePlayer.inventory.currentItem = i
                    return true
                }
            }
        }
        return false
    }

    /**
     * Move the the passed inv slot
     */
    fun setInvSlot(slot: Int) {
        Mouse.setBlocking(false)
        if (DuckDueller.mc.thePlayer != null && DuckDueller.mc.thePlayer.inventory != null) {
            DuckDueller.mc.thePlayer.inventory.currentItem = slot
        }
        // bruh
    }

    /**
     * How many of an item are in the hotbar (name match, like setInvItem)
     */
    /** how many of an item we carry anywhere (hotbar and main inventory): arrows don't have to be on the hotbar */
    fun countAll(item: String): Int {
        val _item = item.lowercase()
        var total = 0
        val inv = DuckDueller.mc.thePlayer?.inventory ?: return 0
        for (i in 0 until inv.mainInventory.size) {
            val stack = inv.mainInventory[i]
            if (stack != null && stack.unlocalizedName.lowercase().contains(_item)) total += stack.stackSize
        }
        return total
    }

    fun countHotbar(item: String): Int {
        val _item = item.lowercase()
        var total = 0
        if (DuckDueller.mc.thePlayer != null && DuckDueller.mc.thePlayer.inventory != null) {
            for (i in 0..8) {
                val stack = DuckDueller.mc.thePlayer.inventory.getStackInSlot(i)
                if (stack != null && stack.unlocalizedName.lowercase().contains(_item)) {
                    total += stack.stackSize
                }
            }
        }
        return total
    }

    /**
     * Checks it the player has this item in their inventory
     */
    fun hasItem(item: String): Boolean {
        val _item = item.lowercase()
        if (DuckDueller.mc.thePlayer != null) {
            for (itemStack in DuckDueller.mc.thePlayer.getInventory()) {
                if (itemStack.unlocalizedName.lowercase().contains(_item)) {
                    return true
                }
            }
        }
        return false
    }

}