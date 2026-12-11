package best.spaghetcodes.duckdueller.core

import best.spaghetcodes.duckdueller.DuckDueller
import gg.essential.api.EssentialAPI
import net.minecraft.client.settings.KeyBinding
import net.minecraftforge.fml.client.registry.ClientRegistry
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import net.minecraftforge.fml.common.gameevent.TickEvent.ClientTickEvent
import org.lwjgl.input.Keyboard

object KeyBindings {

    val toggleBotKeyBinding = KeyBinding("duck.toggleBot", Keyboard.KEY_SEMICOLON, "category.duck")
    val configGuiKeyBinding = KeyBinding("duck.configGui", Keyboard.KEY_RSHIFT, "category.duck")
    val toggleAutoClickKeyBinding = KeyBinding("duck.toggleAutoClick", Keyboard.KEY_APOSTROPHE, "category.duck")

    fun register() {
        ClientRegistry.registerKeyBinding(toggleBotKeyBinding)
        ClientRegistry.registerKeyBinding(configGuiKeyBinding)
        ClientRegistry.registerKeyBinding(toggleAutoClickKeyBinding)
    }

    @SubscribeEvent
    fun onTick(ev: ClientTickEvent) {
        if (configGuiKeyBinding.isPressed) {
            EssentialAPI.getGuiUtil().openScreen(DuckDueller.config?.gui())
        }
        if (toggleAutoClickKeyBinding.isPressed) {
            val c = DuckDueller.config
            if (c != null) {
                c.autoClick = !c.autoClick
                c.markDirty()
                c.writeData()
                DuckDueller.mc.thePlayer?.addChatMessage(net.minecraft.util.ChatComponentText(
                    "\u00a7e[Duck] Auto click " + if (c.autoClick) "\u00a7aON" else "\u00a7cOFF"))
            }
        }
    }

}