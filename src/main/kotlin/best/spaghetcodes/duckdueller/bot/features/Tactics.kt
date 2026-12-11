package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.util.BlockPos
import net.minecraft.util.MathHelper
import net.minecraft.world.World
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Shared PvP helpers: the "rod first" opener, automatic jumping over one block steps and a bit of shared state
 * for the retreat behaviour.
 */
object Tactics {

    // while this is in the future Movement.stopJumping() is ignored, so a step jump can't be cancelled by the bot's own logic
    @Volatile var forceJumpUntil = 0L

    // when the last rod hit landed, used to charge straight in after a rod knockback
    @Volatile var lastRodHit = 0L

    // true once the first rod of this fight has been thrown
    @Volatile var rodOpenerDone = false

    // retreat state: currently running away (true) or standing and rod spamming (false)
    @Volatile var fleeing = false
    @Volatile var corneredUntil = 0L

    private var lastStepJump = 0L

    fun reset() {
        forceJumpUntil = 0L
        lastRodHit = 0L
        rodOpenerDone = false
        fleeing = false
        corneredUntil = 0L
    }

    /**
     * Whether the bot should throw a rod right now. The first rod of a fight is thrown as early as possible
     * (everything is much easier to combo when the opponent has been knocked back), after that the bot rods
     * again whenever it has some distance and isn't in the middle of a combo.
     */
    fun shouldRod(distance: Float, combo: Int, opponentCombo: Int, facingAway: Boolean): Boolean {
        if (Mouse.isUsingProjectile() || Mouse.isUsingPotion() || Mouse.isRunningAway() || Mouse.rClickDown) return false
        if (combo >= 2) return false
        if (opponentCombo >= 2 && distance < 4.5f) return false

        val now = System.currentTimeMillis()
        return if (!rodOpenerDone) {
            distance in 3.5f..12f
        } else {
            distance in 4.5f..10f && !facingAway && now - Adaptive.lastRodCast > 900
        }
    }

    /**
     * True if a hit that was just registered was the fishing rod and not the sword.
     */
    fun isRodHit(distance: Float): Boolean {
        val held = DuckDueller.mc.thePlayer?.heldItem?.unlocalizedName?.lowercase() ?: ""
        if (held.contains("rod")) return true
        // the sword can't reach this far, so a hit shortly after a cast must have been the hook
        return distance >= 3.6f && System.currentTimeMillis() - Adaptive.lastRodCast < 1500
    }

    fun rodHit() {
        lastRodHit = System.currentTimeMillis()
    }

    fun recentlyRodHit(): Boolean = System.currentTimeMillis() - lastRodHit < 600

    private fun solid(world: World, pos: BlockPos): Boolean {
        val state = world.getBlockState(pos)
        return state.block.getCollisionBoundingBox(world, pos, state) != null
    }

    /**
     * Call every tick while playing. Jumps when the player is about to walk into a block that is one higher than
     * the one they are standing on (and there is room to get onto it).
     */
    fun stepJumpTick() {
        val mc = DuckDueller.mc
        val player = mc.thePlayer ?: return
        val world = mc.theWorld ?: return
        if (!player.onGround) return
        if (!(Movement.forward() || Movement.backward())) return

        val now = System.currentTimeMillis()
        if (now - lastStepJump < 300) return

        // direction we are actually moving in, falling back to the direction we are looking
        var dx = player.posX - player.prevPosX
        var dz = player.posZ - player.prevPosZ
        val speed = sqrt(dx * dx + dz * dz)
        if (speed > 0.04) {
            dx /= speed
            dz /= speed
        } else {
            val yaw = Math.toRadians(player.rotationYaw.toDouble())
            val sign = if (Movement.forward() && !Movement.backward()) 1.0 else -1.0
            dx = -sin(yaw) * sign
            dz = cos(yaw) * sign
        }

        val feetY = MathHelper.floor_double(player.posY + 0.01)
        val aheadX = MathHelper.floor_double(player.posX + dx * 0.75)
        val aheadZ = MathHelper.floor_double(player.posZ + dz * 0.75)
        val low = BlockPos(aheadX, feetY, aheadZ)
        val room = !solid(world, low.up()) && !solid(world, low.up(2))

        val blocked = solid(world, low)
        if (room && (blocked || player.isCollidedHorizontally)) {
            lastStepJump = now
            forceJumpUntil = now + 220
            Movement.startJumping()
            TimeUtils.setTimeout(fun () {
                Movement.stopJumping()
            }, 230)
        }
    }

}
