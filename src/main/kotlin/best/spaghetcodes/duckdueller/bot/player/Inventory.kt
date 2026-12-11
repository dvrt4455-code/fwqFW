package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller

object Inventory {

    /**
     * Sets the players current item to the item passed
     */
    fun setInvItem(item: String): Boolean {
        val _item = item.lowercase()
        if (DuckDueller.mc.thePlayer != null && DuckDueller.mc.thePlayer.inventory != null) {
            if (_item == "rod") {
                val slot = bestRodSlot()
                if (slot != -1) {
                    val inv = DuckDueller.mc.thePlayer.inventory
                    if (inv.currentItem != slot) {
                        best.spaghetcodes.duckdueller.bot.HumanCheck.switched(slot, inv.getStackInSlot(slot).unlocalizedName.removePrefix("item."))
                    }
                    inv.currentItem = slot
                    return true
                }
                return false
            }
            for (i in 0..8) {
                val stack = DuckDueller.mc.thePlayer.inventory.getStackInSlot(i)
                if (stack != null && stack.unlocalizedName.lowercase().contains(_item)) {
                    if (DuckDueller.mc.thePlayer.inventory.currentItem != i) {
                        best.spaghetcodes.duckdueller.bot.HumanCheck.switched(i, stack.unlocalizedName.removePrefix("item."))
                    }
                    DuckDueller.mc.thePlayer.inventory.currentItem = i
                    return true
                }
            }
        }
        return false
    }

    /**
     * With more than one rod in the hotbar, the one with the most durability left (lowest damage), so they wear
     * down evenly and none breaks mid fight. On a tie it keeps the one already in hand, otherwise the leftmost.
     * -1 if there's no rod.
     */
    fun bestRodSlot(): Int {
        val inv = DuckDueller.mc.thePlayer?.inventory ?: return -1
        var best = -1
        var bestLeft = -1
        for (i in 0..8) {
            val stack = inv.getStackInSlot(i) ?: continue
            if (!stack.unlocalizedName.lowercase().contains("rod")) continue
            val left = if (stack.isItemStackDamageable) stack.maxDamage - stack.itemDamage else Int.MAX_VALUE
            if (left > bestLeft || (left == bestLeft && i == inv.currentItem)) {
                best = i
                bestLeft = left
            }
        }
        return best
    }

    /**
     * Set the current inventory item (by itemDamage, use for potions etc)
     */
    fun setInvItemByDamage(itemDamage: Int): Boolean {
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
        if (DuckDueller.mc.thePlayer != null && DuckDueller.mc.thePlayer.inventory != null) {
            DuckDueller.mc.thePlayer.inventory.currentItem = slot
        }
        // bruh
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