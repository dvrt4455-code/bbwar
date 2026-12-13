package best.spaghetcodes.bbwar.bot.bots

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.BotBase
import best.spaghetcodes.bbwar.bot.DebugLog
import best.spaghetcodes.bbwar.bot.StateManager
import best.spaghetcodes.bbwar.bot.bedwars.BwActions
import best.spaghetcodes.bbwar.bot.bedwars.BwAim
import best.spaghetcodes.bbwar.bot.bedwars.BwHuman
import best.spaghetcodes.bbwar.bot.features.MeleeBrain
import best.spaghetcodes.bbwar.bot.player.Combat
import best.spaghetcodes.bbwar.utils.RandomUtils
import best.spaghetcodes.bbwar.utils.TimeUtils
import best.spaghetcodes.bbwar.utils.WorldUtils
import best.spaghetcodes.bbwar.bot.Session
import best.spaghetcodes.bbwar.bot.bedwars.BwWorld
import best.spaghetcodes.bbwar.bot.bedwars.Navigator
import best.spaghetcodes.bbwar.bot.bedwars.BwScoreboard
import best.spaghetcodes.bbwar.bot.bedwars.Shop
import best.spaghetcodes.bbwar.bot.player.Mouse
import best.spaghetcodes.bbwar.bot.player.Movement
import best.spaghetcodes.bbwar.utils.ChatUtils
import kotlin.math.abs
import net.minecraft.block.Block
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.init.Blocks
import net.minecraft.network.Packet
import net.minecraft.network.play.server.S22PacketMultiBlockChange
import net.minecraft.network.play.server.S23PacketBlockChange
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.item.ItemArmor
import net.minecraft.util.BlockPos
import net.minecraft.util.EnumFacing
import net.minecraft.util.Vec3

/**
 * Bed Wars: collect iron, buy wool / a sword / a pickaxe, bridge to the nearest enemy bed, break it,
 * then hunt the remaining players. Fights anyone who comes close. After dying it collects a little
 * iron, buys wool and carries on; once eliminated it queues the next game.
 */
class Bedwars : BotBase("/play bedwars_four_four") {

    override fun getName(): String = "Bed Wars"

    override val duelFeatures: Boolean = false // no match throwing / Hubber leaving in Bed Wars

    // ------------------------------------------------------------------ what we may break

    /** Blocks the shop sells (the only kinds players can place, so the only kinds worth trying to break). */
    private val SHOP_BLOCKS = setOf(
        Blocks.wool, Blocks.stained_hardened_clay, Blocks.hardened_clay, Blocks.glass, Blocks.stained_glass,
        Blocks.end_stone, Blocks.planks, Blocks.obsidian, Blocks.ladder
    )

    /** Spots where a player placed a block during this game (seen as block updates from the server). */
    private val placed: MutableSet<Long> = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    // win / loss for the stats bar: one result per game
    private var resultCounted = false

    private fun countResult(win: Boolean, why: String) {
        if (resultCounted) return
        resultCounted = true
        if (win) Session.wins++ else Session.losses++
        DebugLog.event("bedwars: ${if (win) "WIN" else "loss"} ($why)")
    }

    override fun onServerPacket(packet: Packet<*>) {
        // Hypixel shows a "VICTORY!" title when our team wins
        if (packet is net.minecraft.network.play.server.S45PacketTitle && packet.message != null) {
            val t = ChatUtils.removeFormatting(packet.message.unformattedText)
            if (t.contains("VICTORY", ignoreCase = true)) countResult(true, "victory title")
            else if (t.contains("GAME OVER", ignoreCase = true)) countResult(false, "game over title")
        }
        if (!inGame) return
        when (packet) {
            is S23PacketBlockChange -> notePlaced(packet.blockPosition, packet.blockState?.block)
            is S22PacketMultiBlockChange -> for (u in packet.changedBlocks) notePlaced(u.pos, u.blockState?.block)
        }
    }

    @Volatile private var defenceHitAt = 0L

    private fun notePlaced(pos: BlockPos?, block: Block?) {
        if (pos == null) return
        val own = ownBed
        if (own != null && (block == null || block == Blocks.air) && pos.distanceSq(own) <= 4.5 * 4.5 &&
            mc.theWorld?.getBlockState(pos)?.block != Blocks.air) defenceHitAt = System.currentTimeMillis()
        if (block != null && block in SHOP_BLOCKS) {
            placed.add(pos.toLong())
            // who placed it is worked out on the game thread (this is the network thread)
            pendingOwner.add(pos)
        } else { placed.remove(pos.toLong()); enemyPlaced.remove(pos.toLong()) }
    }
    private val enemyPlaced: MutableSet<Long> = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())
    private val pendingOwner = java.util.concurrent.ConcurrentLinkedQueue<BlockPos>()

    /**
     * Blocks placed since last tick: placed by an enemy? (one of them right there, none of us closer) - those
     * we may break even next to our own bed (an enemy boxing himself in at our bed).
     */
    private fun sortOwners() {
        val w = mc.theWorld ?: return
        val me = mc.thePlayer ?: return
        while (true) {
            val pos = pendingOwner.poll() ?: break
            var enemyD = 5.0 * 5.0
            var oursD = Double.MAX_VALUE
            for (e in w.playerEntities) {
                val d = e.getDistanceSq(pos)
                if (e === me || sameArmorColor(me, e)) { if (d < oursD) oursD = d }
                else if (armorColor(e) != null && d < enemyD) enemyD = d
            }
            if (enemyD < 5.0 * 5.0 && enemyD < oursD) enemyPlaced.add(pos.toLong())
        }
    }

    /** Wool in another team's colour (ours is the colour of the wool we buy). */
    private fun enemyWool(pos: BlockPos): Boolean {
        val st = mc.theWorld.getBlockState(pos)
        if (st.block != Blocks.wool) return false
        val mine = mc.thePlayer.inventory.mainInventory.firstOrNull { it?.item == net.minecraft.item.Item.getItemFromBlock(Blocks.wool) }?.metadata ?: return false
        return st.block.getMetaFromState(st) != mine
    }

    /**
     * Hypixel only lets you break blocks players placed. We break a block only if it's a shop block AND
     * we saw it get placed this game (or it's right around an enemy bed: their defence, placed before we
     * could see it). NEVER anything near our own bed: that's our team's defence.
     */
    private fun canBreak(pos: BlockPos): Boolean {
        val b = BwWorld.block(pos)
        if (b !in SHOP_BLOCKS) return false
        if (BwActions.unbreakable.contains(pos.toLong())) return false
        val own = ownBed ?: generator
        if (own != null && own.distanceSq(pos) <= 9.0 * 9.0) {
            // our base: our team's defence stays - but what an enemy put down here (boxing himself in at our
            // bed) gets broken so we can get at him
            return enemyPlaced.contains(pos.toLong()) || enemyWool(pos)
        }
        if (placed.contains(pos.toLong())) return true
        // a bed's defence (placed before we could see it): only around and over the bed itself - the island
        // it stands on (at or under the bed's floor) is the map
        fun defenceOf(bd: BlockPos) = pos.y >= bd.y && pos.y <= bd.y + 3 && abs(pos.x - bd.x) <= 3 && abs(pos.z - bd.z) <= 3
        val bed = targetBed
        return (bed != null && defenceOf(bed)) || enemyBeds.any { defenceOf(it) }
    }

    override val queueCommand: String
        get() = when (DuckDueller.config?.bedwarsMode ?: 0) {
            0 -> "/play bedwars_eight_one"
            1 -> "/play bedwars_eight_two"
            2 -> "/play bedwars_four_three"
            else -> "/play bedwars_four_four"
        }

    private enum class Step { IDLE, FIND_GEN, SCAN, COLLECT, TO_SHOP, SHOPPING, SORT, TO_BED, BREAK_BED, HUNT, HOME, DEAD, GEMS }

    private var step = Step.IDLE
    private var inGame = false
    private var lastTick = -1

    private var spawn: BlockPos? = null
    private var scan: BwWorld.BedScan? = null
    private var ownBed: BlockPos? = null
    private val enemyBeds = ArrayList<BlockPos>()
    private val enemyBases = ArrayList<BlockPos>() // where each enemy base is (kept after its bed is gone)
    private val seenBeds = HashSet<BlockPos>()     // bed blocks we've actually seen (a guess isn't one)
    private val goneBeds = HashSet<BlockPos>()     // beds we know are gone
    private var huntBase = 0
    private var targetBed: BlockPos? = null
    private var generator: BlockPos? = null

    private var collectUntilIron = 36
    private var collectStartedAt = 0L
    private var deadSince = 0L
    private var stuckCount = 0
    private var fighting = false
    private var ownBedGone = false

    // finding the generator: face the middle and back up until iron / gold lands in our inventory
    private var genSearchStart = 0L
    private var resourcesAtStart = 0

    // ------------------------------------------------------------------ game start / end

    override fun isGameStartMessage(text: String): Boolean = text.contains("Protect your bed and destroy the enemy beds")

    override fun isGameEndMessage(text: String): Boolean = text.contains("1st Killer") || text.contains("Reward Summary")

    private var gameWorld: net.minecraft.world.World? = null
    private var lobbySince = 0L

    /**
     * Sent out of the game without us noticing (game over we missed, AFK kick, final death we missed): a new
     * world with no team lines on the sidebar (a lobby: compass in the hotbar). Queue the next game.
     */
    private fun leftTheGame(): Boolean {
        val gw = gameWorld ?: return false
        if (mc.theWorld === gw) { lobbySince = 0L; return false }
        if (BwScoreboard.hasTeamLines()) { lobbySince = 0L; return false }
        val now = System.currentTimeMillis()
        if (lobbySince == 0L) { lobbySince = now; return true }
        if (now - lobbySince < 3000) { Movement.clearAll(); return true } // give the sidebar a moment to show up
        eliminated("in a lobby now (left the game's world)")
        return true
    }

    private fun eliminated(why: String) {
        if (!inGame) return
        countResult(false, "eliminated")
        ChatUtils.info("Bed Wars: eliminated, queueing the next game")
        DebugLog.event("bedwars: eliminated ($why), queueing the next game now")
        inGame = false
        // queue the next game ourselves, right now: type the command (the paper right-click doesn't work), and
        // again every 4 s while we're still in this game's world (a command that got lost / ignored)
        selfQueued = true
        val world = mc.theWorld
        for (k in 0..2) TimeUtils.setTimeout(fun () {
            if (inGame) return // a new game already started
            if (k > 0 && mc.theWorld !== world) return // we've left this game already
            DebugLog.event("bedwars: queueing (${queueCommand})${if (k > 0) " again" else ""}")
            ChatUtils.sendAsPlayer(queueCommand)
        }, 250 + k * 4000)
        endGameNow()
    }

    /** Bed Wars tells us what happened in chat: use it instead of guessing from the screen. */
    override fun onChatMessage(text: String) {
        if (!inGame) return
        val t = text.trim()
        when {
            // out of this game (died with no bed): queue the next one right away
            t.startsWith("You have been eliminated!") || t.contains("Your bed was destroyed so you are a spectator") ||
                (t.contains("FINAL KILL") && mc.thePlayer != null && t.startsWith(mc.thePlayer.name + " ")) -> eliminated(t)
            t.startsWith("You have respawned!") -> DebugLog.event("bedwars: respawned (chat)")
            // our final kill ("Someone was killed by <us>. FINAL KILL!")
            t.contains("FINAL KILL") && mc.thePlayer != null && t.contains(mc.thePlayer.name) && !t.startsWith(mc.thePlayer.name + " ") -> {
                Session.finalKills++
                DebugLog.event("bedwars: FINAL KILL ($t)")
            }
            t.contains("BED DESTRUCTION") && t.contains("Your Bed") -> {
                ownBedGone = true; if (ownBedGoneAt == 0L) ownBedGoneAt = System.currentTimeMillis(); if (ownBedGoneAt == 0L) ownBedGoneAt = System.currentTimeMillis()
                DebugLog.event("bedwars: our bed was destroyed")
            }
            // we broke one (the bed block may never have been visible to us)
            t.contains("BED DESTRUCTION") && mc.thePlayer != null && t.contains(mc.thePlayer.name) -> {
                Session.bedsBroken++
                val b = targetBed
                if (b != null) {
                    goneBeds.add(b)
                    DebugLog.event("bedwars: chat says we broke the bed at $b")
                }
            }
            // Hypixel's AFK warning: move a little (forward, right, left, back) like the reference bot
            t.contains("You will be afk") -> {
                DebugLog.event("bedwars: afk warning, moving")
                Movement.startForward()
                TimeUtils.setTimeout(fun () { Movement.stopForward(); Movement.startRight() }, 500)
                TimeUtils.setTimeout(fun () { Movement.stopRight(); Movement.startLeft() }, 1000)
                TimeUtils.setTimeout(fun () { Movement.stopLeft() }, 1500)
            }
        }
    }

    override fun canAutoQueue(): Boolean = !inGame

    /**
     * A 4v4v4v4 lobby can take minutes to fill: stay where we are and only look for another game if none has
     * started after 5 minutes (requeueing sooner would just start the wait over in another lobby).
     */
    override fun noGameRequeueSeconds(): Int = 300

    override fun onGameStart() {
        ChatUtils.info("BBWar version ${best.spaghetcodes.bbwar.DuckDueller.VERSION}")
        val p = mc.thePlayer ?: return
        inGame = true
        spawn = BwWorld.feet()
        scan = BwWorld.BedScan(spawn!!, 140, 20) // 4v4v4v4 maps: the bases are far apart
        ownBed = null
        enemyBeds.clear()
        enemyBases.clear()
        seenBeds.clear()
        goneBeds.clear()
        BwScoreboard.reset()
        gameWorld = mc.theWorld
        lobbySince = 0L
        resultCounted = false
        ownBedGoneAt = 0L
        bedDeaths.clear()
        badTossDirs.clear(); lastTossAt = 0L; tossPauseUntil = 0L
        trail.clear()
        huntBase = 0
        huntVisited.clear()
        repositionTo = null
        targetBed = null
        generator = null
        ownBedGone = false
        defending = false
        defenceHitAt = 0L
        chasing = false
        guarding = false
        towering = false
        genSearchStart = 0L
        placed.clear()
        Navigator.canBreak = { canBreak(it) }
        fighting = false
        stuckCount = 0
        collectUntilIron = DuckDueller.config?.bedwarsIron ?: 36
        BwHuman.newGame()     // this game's movement style
        MeleeBrain.newMatch() // and fighting style
        go(Step.FIND_GEN)
        ChatUtils.info("Bed Wars: finding our generator...")
        DebugLog.event("bedwars: game start at ${spawn}, health ${p.health}")
    }

    override fun onGameEnd() {
        if (!resultCounted) TimeUtils.setTimeout(fun () { if (!resultCounted) countResult(false, "game ended, no victory title") }, 2500)
        if (inGame || step != Step.IDLE) DebugLog.endGame("game over (last step $step)")
        inGame = false
        go(Step.IDLE)
        stopFight()
        Navigator.stop()
        Shop.abort()
        Movement.clearAll()
    }

    /** The nearest enemy that's alive and visible (not a teammate, not a spectator). */
    override fun findOpponent(): EntityPlayer? {
        val me = mc.thePlayer ?: return null
        var best: EntityPlayer? = null
        var bestD = 80.0 * 80.0
        for (e in mc.theWorld.playerEntities) {
            if (e === me || e.isInvisible || e.isDead || e.health <= 0f || e.isSpectator) continue
            if (me.isOnSameTeam(e) || sameArmorColor(me, e)) continue
            // Hypixel's NPCs / hologram players: scrambled names and not in the tab list
            if (e.name.contains("§") || mc.netHandler?.getPlayerInfo(e.uniqueID) == null) continue
            if (armorColor(e) == null) continue // shopkeepers and other NPCs wear no team armour
            if ((unreachable[e.name] ?: 0L) > System.currentTimeMillis() && me.hurtTime == 0) continue // behind a wall
            // the one that matters: close AND on about our level (reachable) beats one far above / below us
            val dy = Math.abs(e.posY - me.posY)
            var d = me.getDistanceSqToEntity(e) + (if (dy > 3) 400.0 + dy * dy * 4 else 0.0)
            // their bed is gone: a kill is a FINAL kill, so they're worth a bit of a detour (not one across the map
            // while someone else is in our face)
            if (d < 30.0 * 30.0 && BwScoreboard.teamOf(e) in BwScoreboard.bedlessCodes()) d *= 0.6
            // stick with who we're fighting (no flipping to someone else mid-fight), and hit back whoever hits us
            val real = me.getDistanceSqToEntity(e)
            if (fighting && e.name == fightTarget && real < 9.0 * 9.0) d -= 10000.0
            if (me.hurtTime > 0 && me.lastAttacker === e && real < 6.0 * 6.0) d -= 5000.0
            if (d < bestD) {
                bestD = d
                best = e
            }
        }
        return best
    }

    /** Something solid within 2 blocks under them (not jumping a gap / falling into the void). */
    private fun standingOnSomething(e: EntityPlayer): Boolean {
        val b = BlockPos(e.posX, e.posY - 0.2, e.posZ)
        return BwWorld.solid(b) || BwWorld.solid(b.down()) || BwWorld.solid(b.down(2))
    }

    /** Moving toward us (closing in), from their last-tick movement. */
    private fun approaching(e: EntityPlayer): Boolean {
        val p = mc.thePlayer
        val vx = e.posX - e.prevPosX
        val vz = e.posZ - e.prevPosZ
        val tx = p.posX - e.posX
        val tz = p.posZ - e.posZ
        val len = Math.sqrt(tx * tx + tz * tz).coerceAtLeast(0.01)
        return (vx * tx + vz * tz) / len > 0.08
    }

    /** Standing on a narrow line of blocks over the void (a bridge), not on an island. */
    private fun onABridge(e: EntityPlayer): Boolean {
        val below = BlockPos(e.posX, e.posY - 0.5, e.posZ)
        if (!BwWorld.solid(below)) return false
        var n = 0
        for (dx in -1..1) for (dz in -1..1) if (BwWorld.solid(below.add(dx, 0, dz))) n++
        return n <= 4
    }

    /** In Bed Wars each team wears its colour of leather armour: same colour = teammate. */
    private fun sameArmorColor(a: EntityPlayer, b: EntityPlayer): Boolean {
        val ca = armorColor(a) ?: return false
        val cb = armorColor(b) ?: return false
        return ca == cb
    }

    private fun armorColor(p: EntityPlayer): Int? {
        for (slot in 0..3) {
            val stack = p.getCurrentArmor(slot) ?: continue
            val item = stack.item as? ItemArmor ?: continue
            if (item.armorMaterial == ItemArmor.ArmorMaterial.LEATHER) return item.getColor(stack)
        }
        return null
    }

    // ------------------------------------------------------------------ every tick

    override fun onTick() {
        BwActions.markTick()
        val p = mc.thePlayer ?: return
        if (!inGame || mc.theWorld == null) return
        if (p.ticksExisted == lastTick) return // runs twice per tick otherwise
        lastTick = p.ticksExisted
        // a respawn can reset the duels state tracking: we're still in this game
        if (StateManager.state != StateManager.States.PLAYING) StateManager.state = StateManager.States.PLAYING
        forceOpponent(findOpponent())
        // the sidebar: which teams still have a bed; and whose bed is whose (their players hang around it)
        BwScoreboard.update()
        if (leftTheGame()) return
        BwActions.checkGhosts()
        sortOwners()
        if (p.onGround && BwWorld.solid(BwWorld.feet().down())) {
            val f0 = BwWorld.feet()
            if (trail.isEmpty() || trail.last() != f0) { trail.add(f0); if (trail.size > 60) trail.removeAt(0) }
        }
        if (p.ticksExisted % 20 == 0) for (e in mc.theWorld.playerEntities) {
            if (e === p || sameArmorColor(p, e) || armorColor(e) == null) continue
            for (b in enemyBases) if (e.getDistanceSq(b) < 18.0 * 18.0) BwScoreboard.vote(b, e)
        }

        // dead: Bed Wars makes you a flying spectator until you respawn
        val dead = p.capabilities.allowFlying || p.isSpectator
        if (dead) {
            if (step != Step.DEAD) {
                go(Step.DEAD)
                deadSince = System.currentTimeMillis()
                stopFight()
                Navigator.stop()
                Shop.abort()
                Movement.clearAll()
                DebugLog.event("bedwars: died")
                val tb = targetBed
                val lg = lastGround
                if (tb != null && lg != null && lg.distanceSq(tb) < 50.0 * 50.0) {
                    val n = (bedDeaths[tb] ?: 0) + 1
                    bedDeaths[tb] = n
                    if (n >= 2) DebugLog.event("bedwars: died $n times going for the bed at $tb, trying another bed next")
                }
                Shop.resetSkips() // tools dropped a tier
            } else if ((0..8).any { p.inventory.getStackInSlot(it)?.item == net.minecraft.init.Items.paper }) {
                // the spectator hotbar after a FINAL death has "Play Again" paper (a normal respawn wait doesn't):
                // type the queue command right away (again every 4 s while the paper's still there)
                eliminated("Play Again paper in the hotbar")
            } else {
                // died with no bed (we know from chat / the bed check / the scoreboard): that's it, queue now
                // (only if the bed was gone BEFORE we died: broken while we wait to respawn, we still respawn)
                val noBedBefore = ownBedGone && ownBedGoneAt in 1 until deadSince
                val waited = System.currentTimeMillis() - deadSince
                // a normal respawn takes 5 s: give it 8, then a bit more before calling it
                if ((noBedBefore && waited > 2500) || waited > 15000) eliminated(if (noBedBefore) "died with no bed" else "no respawn after 15 s")
            }
            return
        }
        if (step == Step.DEAD) {
            DebugLog.event("bedwars: respawned")
            // enough for the whole next rush at once (not three trips to the shop)
            collectUntilIron = maxOf(DuckDueller.config?.bedwarsRespawnIron ?: 12, ironFor(minOf(wantBlocks, 48))).coerceAtMost(40)
            go(Step.COLLECT)
        }

        // knocked off a bridge: clutch before anything else
        if (clutch()) return
        // carrying diamonds / emeralds away from home: throw them to a teammate or into the void right away
        if (tossGems()) return
        // a fireball coming at us: hit it back (before fights and everything else)
        if (step != Step.SHOPPING && step != Step.SORT && deflectFireball()) return

        checkOwnBed()
        // hurt and someone's coming: eat a golden apple BEFORE the fight, not halfway through it
        if (preHeal()) return

        // our bed first: someone at / heading for it beats collecting, shopping and rushing
        if (DuckDueller.config?.bedwarsFight != false && step != Step.FIND_GEN && !fighting) {
            val raider = bedRaider()
            val home = ownBed
            // go back for it if we're not far off, or from further away when they're right at the bed
            val raiderAtBed = raider != null && home != null && raider.getDistanceSq(home) < 8.0 * 8.0
            if (raider != null && home != null && p.getDistanceSq(home) < (if (raiderAtBed) 80.0 * 80.0 else 55.0 * 55.0)) {
                if (step == Step.SORT) {
                    if (mc.currentScreen != null) mc.thePlayer.closeScreen()
                    go(nextTarget())
                }
                if (step == Step.SHOPPING) {
                    Shop.abort()
                    go(Step.TO_SHOP) // back to the shop once it's dealt with
                }
                if (!defending) {
                    defending = true
                    DebugLog.event("bedwars: our bed is at risk (${raider.name} ${"%.1f".format(Math.sqrt(raider.getDistanceSq(home)))} blocks from it), going back to defend")
                    ChatUtils.info("Bed Wars: defending our bed from ${raider.name}")
                }
                val rd = p.getDistanceToEntity(raider)
                if (rd < 6f && abs(raider.posY - p.posY) < 3.0) {
                    fighting = true
                    stallKey = ""
                    fightTarget = raider.name
                    Navigator.stop()
                    DebugLog.event("bedwars: fighting ${raider.name} at ${"%.1f".format(rd)} (defending)")
                    fight(rd)
                    return
                }
                chasing = true
                guarding = false
                chase(raider)
                return
            }
            if (defending) {
                defending = false
                chasing = false
                Navigator.stop()
                DebugLog.event("bedwars: bed safe again")
            }
        }
        if (!fighting && step != Step.SHOPPING && step != Step.SORT && lootShopping()) return

        // an enemy team's Dream Defender (iron golem) or Bedbug (silverfish) on us: fight it (when no player
        // is in our face)
        val mob = hostileMob()
        if (mob != null) {
            val pe = opponent()
            if (pe == null || p.getDistanceToEntity(pe) > 4f) {
                fightMob(mob)
                return
            }
        } else if (mobLogged != null) {
            mobLogged = null
            Mouse.stopLeftAC()
        }

        // above an enemy after building up: go over to them up here (not back down some other way)
        if (!fighting && heightPlay()) return

        // at their bed: keep breaking it, or fight?
        if (step == Step.BREAK_BED && opponent() != null && commitToBed()) {
            if (fighting) stopFight()
            breakBed()
            return
        }

        // fighting comes first when someone is close
        val enemy = opponent()
        val enemyDist = if (enemy != null) p.getDistanceToEntity(enemy) else 999f
        val reachable = enemy != null && (abs(enemy.posY - p.posY) < 3.0 || (p.hurtTime > 0 && enemyDist < 4.5f) ||
            (p.posY - enemy.posY in 0.0..4.5 && enemyDist < 6f)) // above them: come down on them
        // a fight across a gap (they're on the far side, nobody can reach): don't stand at the edge waiting,
        // go to them (the route can jump a small gap or bridge), unless they hit us
        val nowF = System.currentTimeMillis()
        if (fighting && enemy != null && enemyDist > 3.4f && enemyDist < 8f && !groundBetween(enemy) && p.hurtTime == 0 &&
            standingOnSomething(enemy)) {
            if (standoffSince == 0L) standoffSince = nowF
            if (nowF - standoffSince > 900) {
                standoffSince = 0L
                fightPauseUntil = nowF + 2500
                stopFight()
                DebugLog.event("bedwars: ${enemy.name} is across a gap, going over to them")
            }
        } else standoffSince = 0L
        if (nowF < fightPauseUntil && enemy != null && p.hurtTime == 0 && enemyDist > 3.2f && enemyDist < 10f && standingOnSomething(enemy)) {
            chasing = true
            chase(enemy)
            return
        }
        if (DuckDueller.config?.bedwarsFight != false && enemy != null && enemyDist < 6f && reachable && step != Step.SHOPPING && step != Step.SORT) {
            if (!fighting) {
                fighting = true
                stallKey = ""
                fightTarget = enemy.name
                Navigator.stop()
                DebugLog.event("bedwars: fighting ${enemy.name} at ${"%.1f".format(enemyDist)}")
            }
            fight(enemyDist)
            return
        }
        if (fighting && (enemy == null || enemyDist > 9f)) stopFight()
        if (fighting) {
            fight(enemyDist)
            return
        }

        // what to do about the enemy, in order:
        //  being hit by someone right here (any level) -> fight back (the fight block above takes 6 blocks)
        //  someone at our bed -> go get them
        //  someone closing in on us, on our level -> meet them
        //  someone close on open ground -> run at them
        //  someone bridging over to our island while we're home -> wait where their bridge lands, knock them off
        if (DuckDueller.config?.bedwarsFight != false && enemy != null && step != Step.SHOPPING && step != Step.SORT && step != Step.FIND_GEN) {
            val home = ownBed ?: generator
            val atOurBed = home != null && !ownBedGone && enemy.getDistanceSq(home) < 10.0 * 10.0 &&
                abs(enemy.posY - home.y) < 4 && p.getDistanceSq(home) < 40.0 * 40.0
            val sameLevel = abs(enemy.posY - p.posY) < 2.5
            val closingIn = enemyDist < 12f && sameLevel && approaching(enemy) && !Navigator.isBridging()
            val runnable = enemyDist < 16f && sameLevel && groundBetween(enemy)
            val now2 = System.currentTimeMillis()
            if (!chasing) chaseStart = now2
            // a chase that isn't closing in for 10 s: let it go and get back to what we were doing
            val chaseOk = now2 - chaseStart < 10000 || enemyDist < 8f
            if ((atOurBed || closingIn || runnable) && chaseOk) {
                if (!chasing) DebugLog.event("bedwars: going for ${enemy.name} (${when {
                    atOurBed -> "at our bed"; closingIn -> "coming at us"; else -> "close by" }}, ${"%.1f".format(enemyDist)} blocks)")
                chasing = true
                guarding = false
                if (PATIENT_FIGHTS && closingIn && !atOurBed && letThemCome(enemy, enemyDist)) return
                chase(enemy)
                return
            }
            // home and someone's bridging over to us: guard where they'll land
            val atHome = home != null && p.getDistanceSq(home) < 25.0 * 25.0 && (step == Step.COLLECT || step == Step.HOME || step == Step.TO_SHOP)
            val guardNow = atHome && home != null && !ownBedGone && onABridge(enemy) && enemy.getDistanceSq(home) < 40.0 * 40.0 && approachingBase(enemy, home)
            if (guardNow) guardHoldUntil = now2 + 3000
            // keep guarding a few seconds once started (their bridging stops and starts: don't flip back and forth)
            if (home != null && (guardNow || (guarding && now2 < guardHoldUntil && enemy.getDistanceSq(home) < 45.0 * 45.0))) {
                if (!guarding) DebugLog.event("bedwars: ${enemy.name} is bridging over to us, waiting where they'll land")
                guarding = true
                guard(enemy, home)
                return
            }
            if (guarding) {
                guarding = false
                Navigator.stop()
            }
        }
        if (chasing) {
            chasing = false
            Navigator.stop()
            Movement.clearAll()
        }

        // diamonds / emeralds (Bed Wars xp): grab them whenever they're about
        if (gemTrip()) return

        when (step) {
            Step.GEMS -> gems()
            Step.FIND_GEN -> findGenerator()
            Step.SCAN -> {
                scan?.step()
                if (scan?.done == true) {
                    sortBeds()
                    go(Step.COLLECT)
                }
            }
            Step.COLLECT -> {
                // at the generator with nobody about and the hotbar in a mess (after dying, pick-ups): fix it
                val calm = opponent()?.let { it.getDistanceToEntity(p) > 15f } ?: true
                if (calm && p.onGround && System.currentTimeMillis() - lastHotbarCheck > 15000) {
                    lastHotbarCheck = System.currentTimeMillis()
                    if (Shop.hotbarWrong()) { DebugLog.event("bedwars: hotbar out of order, sorting it"); sortThenCollect = true; sortStart = 0L; go(Step.SORT); return }
                }
                collect()
            }
            Step.TO_SHOP -> toShop()
            Step.SHOPPING -> if (Shop.tick()) { sortStart = 0L; go(Step.SORT) }
            Step.SORT -> if (Shop.sortHotbar(sortStartOrNow())) { if (sortThenCollect) { sortThenCollect = false; go(Step.COLLECT) } else afterShopping() }
            Step.TO_BED -> toBed()
            Step.BREAK_BED -> breakBed()
            Step.HUNT -> hunt()
            Step.HOME -> home()
            else -> {}
        }
    }

    // ------------------------------------------------------------------ steps

    /**
     * Our bed is the one nearest our spawn. Hypixel's 4-team maps are built around (0, 0) with the bases a
     * quarter-turn apart, so the enemy beds are our bed turned 90, 180 and 270 degrees around the middle:
     * that finds them even when they're too far away to be loaded. Beds we actually saw replace the guesses.
     */
    private fun sortBeds() {
        val s = generator ?: spawn ?: return
        val seen = BwWorld.distinctBeds(scan?.beds ?: emptyList()).sortedBy { it.distanceSq(s) }
        ownBed = seen.firstOrNull()
        enemyBeds.clear()
        // didn't see our bed (not loaded yet?): our spawn is next to it, close enough to work from
        val own = ownBed ?: generator ?: s
        val others = (if (ownBed != null) seen.drop(1) else seen).toMutableList()
        if ((own.x * own.x + own.z * own.z) > 20 * 20) {
            val turns = listOf(
                BlockPos(-own.z, own.y, own.x),
                BlockPos(-own.x, own.y, -own.z),
                BlockPos(own.z, own.y, -own.x)
            )
            for (guess in turns) {
                val real = others.minByOrNull { it.distanceSq(guess) }
                if (real != null && real.distanceSq(guess) <= 12.0 * 12.0) {
                    enemyBeds.add(real)
                    others.remove(real)
                } else enemyBeds.add(guess)
            }
        }
        enemyBeds.addAll(others) // anything else we saw (an odd map layout)
        enemyBases.addAll(enemyBeds)
        ChatUtils.info("Bed Wars: our bed at ${own.x}, ${own.z}; ${enemyBeds.size} enemy beds to rush")
        DebugLog.event("bedwars: own bed $own, enemy beds $enemyBeds (seen ${seen.size})")
    }

    /** A guessed bed spot: once it's loaded, find the real bed near it (or drop it if there's none). */
    private fun refineBed(guess: BlockPos, r: Int = 10): BlockPos? {
        if (!mc.theWorld.isBlockLoaded(guess)) return guess
        if (BwWorld.isBed(guess)) return guess
        var best: BlockPos? = null
        var bestD = Double.MAX_VALUE
        val own = ownBed
        for (dx in -r..r) for (dz in -r..r) for (dy in -6..6) {
            val b = guess.add(dx, dy, dz)
            if (!mc.theWorld.isBlockLoaded(b)) continue
            if (own != null && b.distanceSq(own) < 20.0 * 20.0) continue // never our own
            if (BwWorld.isBed(b)) {
                val d = b.distanceSq(guess)
                if (d < bestD) { bestD = d; best = b }
            }
        }
        return best
    }

    private var lastIronSeen = 0
    private var stashChest: BlockPos? = null
    private var stashStart = 0L
    private var stashNextClick = 0L
    private var stashDoneUntil = 0L

    /** Diamonds, and emeralds short of a buy (6 for diamond armour), are worth keeping safe. */
    private fun valuablesToStash(): Int {
        val em = BwWorld.count("emerald")
        return BwWorld.count("diamond") - BwWorld.count("swordDiamond") - BwWorld.count("pickaxeDiamond") +
            (if (em in 1..5) em else 0)
    }

    /**
     * Walk to our ender chest (or the team chest) at home, open it and shift-click the valuables in. True while
     * busy with it.
     */
    private fun stash(): Boolean {
        val now = System.currentTimeMillis()
        if (now < stashDoneUntil) return false
        val screen = mc.currentScreen
        if (stashChest == null) {
            if (valuablesToStash() <= 0) return false
            val g = generator ?: return false
            var best: BlockPos? = null
            var bestD = Double.MAX_VALUE
            for (dx in -14..14) for (dz in -14..14) for (dy in -3..4) {
                val b = g.add(dx, dy, dz)
                val bl = BwWorld.block(b)
                if (bl != Blocks.ender_chest && bl != Blocks.chest) continue
                // the ender chest is ours alone: prefer it
                val d = b.distanceSq(g) - (if (bl == Blocks.ender_chest) 400.0 else 0.0)
                if (d < bestD) { bestD = d; best = b }
            }
            if (best == null) { stashDoneUntil = now + 60000; return false }
            stashChest = best
            stashStart = now
            DebugLog.event("bedwars: putting ${valuablesToStash()} diamonds/emeralds in the ${BwWorld.block(best).localizedName} at $best")
        }
        val c = stashChest!!
        if (now - stashStart > 12000) {
            if (screen is net.minecraft.client.gui.inventory.GuiChest) mc.thePlayer.closeScreen()
            stashChest = null; stashDoneUntil = now + 60000
            return false
        }
        if (screen is net.minecraft.client.gui.inventory.GuiChest) {
            if (now < stashNextClick) return true
            stashNextClick = now + RandomUtils.randomIntInRange(150, 280)
            val cont = mc.thePlayer.openContainer
            val chestSlots = cont.inventorySlots.size - 36
            for (i in chestSlots until cont.inventorySlots.size) {
                val st = cont.inventorySlots[i].stack ?: continue
                val n = st.unlocalizedName
                val emeraldOk = n.contains("emerald") && BwWorld.count("emerald") < 6
                if ((n == "item.diamond") || emeraldOk) {
                    mc.playerController.windowClick(cont.windowId, i, 0, 1, mc.thePlayer)
                    return true
                }
            }
            mc.thePlayer.closeScreen()
            DebugLog.event("bedwars: valuables stored")
            stashChest = null; stashDoneUntil = now + 30000
            return false
        }
        val p = mc.thePlayer
        if (p.getDistanceSq(c.x + 0.5, c.y + 0.5, c.z + 0.5) > 3.5 * 3.5) {
            Navigator.goTo(c, 2.5, false)
            Navigator.tick()
            return true
        }
        Navigator.stop()
        Movement.clearAll()
        val off = BwAim.lookAt(Vec3(c.x + 0.5, c.y + 0.7, c.z + 0.5), 25f)
        val mo = mc.objectMouseOver
        if (off < 6f && now >= stashNextClick && mo != null && mo.blockPos == c) {
            stashNextClick = now + 400
            mc.playerController.onPlayerRightClick(p, mc.theWorld, p.heldItem, c, mo.sideHit, mo.hitVec)
            p.swingItem()
        }
        return true
    }
    private var lastIronGainAt = 0L

    private fun collect() {
        val s = spawn ?: return
        val now = System.currentTimeMillis()
        // home with diamonds / emeralds we can't spend: put them in the ender chest (you lose them when you die)
        if (stash()) return
        if (collectStartedAt == 0L) {
            collectStartedAt = now
            lastIronGainAt = now
            lastIronSeen = BwWorld.count("ingotIron")
        }
        val iron = BwWorld.count("ingotIron")
        if (iron > lastIronSeen) lastIronGainAt = now
        lastIronSeen = iron
        val waited = now - collectStartedAt
        val gold = BwWorld.count("ingotGold")
        // sometimes (about every other trip) hang on a bit for the gold for a TNT, when it's close (5+ gold)
        if (iron >= collectUntilIron && tntWait == 0) tntWait = if (RandomUtils.randomIntInRange(0, 99) < 50) 1 else 2
        val waitGold = tntWait == 1 && gold in 5..7 && !BwWorld.has("tnt") && tntWorthIt() && waited < 70000
        if (waitGold && now - tntWaitLog > 8000) { tntWaitLog = now; DebugLog.event("bedwars: waiting for 8 gold for a TNT ($gold now)") }
        if ((iron >= collectUntilIron && !waitGold) || waited > 75000) {
            tntWait = 0
            collectStartedAt = 0L
            Navigator.stop()
            go(Step.TO_SHOP)
            return
        }
        // the generator is where its iron lands: if none has come in for a while, look again where it's lying
        if (now - lastIronGainAt > 8000) {
            val g0 = generator ?: s
            val item = BwWorld.nearestItem("ingotIron", Vec3(g0.x + 0.5, g0.y.toDouble(), g0.z + 0.5), 12.0)
                ?: BwWorld.nearestItem("ingotGold", Vec3(g0.x + 0.5, g0.y.toDouble(), g0.z + 0.5), 12.0)
            if (item != null) {
                val ng = BlockPos(item.posX, item.posY, item.posZ)
                if (ng != generator) {
                    DebugLog.event("bedwars: no iron for a while, the generator's drops are at $ng (was $generator)")
                    generator = ng
                }
            }
            lastIronGainAt = now
        }
        // stand on the generator (saved at the start of the game)
        val g = generator ?: generatorFromItems(s)
        if (g == null) {
            BwHuman.idle(safeAround())
            return
        }
        // far from it (off on another island): bridge back if we have blocks
        val far = mc.thePlayer.getDistanceSq(g) > 20.0 * 20.0
        Navigator.goTo(g, 0.9, far && BwWorld.blockCount() > 0)
        val st = Navigator.tick()
        if (st == Navigator.Status.ARRIVED) {
            // stay ON it (no wandering off): face the middle, where enemies come from
            lookAtMid(2f)
            strandedSince = 0L
        } else if (far && (st == Navigator.Status.NO_BLOCKS || st == Navigator.Status.STUCK)) {
            // stranded on another island with no way back (no blocks): with our bed still up, the quickest way
            // home is the void (we respawn at base in 5 s)
            val now2 = System.currentTimeMillis()
            if (strandedSince == 0L) strandedSince = now2
            if (now2 - strandedSince > 4000 && !ownBedGone && BwWorld.blockCount() < 4) voidHome()
        } else strandedSince = 0L
    }
    private var strandedSince = 0L
    private var voidingUntil = 0L
    private var voidLogged = 0L

    /** Walk off the nearest edge into the void (respawns us at home - only with our bed up). */
    private fun voidHome() {
        val p = mc.thePlayer
        val now = System.currentTimeMillis()
        if (now - voidLogged > 5000) { voidLogged = now; DebugLog.event("bedwars: stranded with no blocks, jumping into the void to respawn at home") }
        voidingUntil = now + 8000 // no clutching this one
        Navigator.stop()
        for (k in 0 until 16) {
            val a = k * 22.5f
            val r = Math.toRadians(a.toDouble())
            val ok = (1..4).any { d ->
                val b = BlockPos(p.posX - Math.sin(r) * d, p.posY - 0.5, p.posZ + Math.cos(r) * d)
                (0..10).none { BwWorld.solid(b.down(it)) }
            }
            if (ok) {
                BwAim.turnTo(a, 10f, 20f)
                Movement.stopSneaking(); Movement.startForward()
                return
            }
        }
        // no edge close by: walk on in any direction until there is one
        Movement.stopSneaking(); Movement.startForward()
    }

    private fun resources(): Int = BwWorld.count("ingotIron") + BwWorld.count("ingotGold")

    /** Where the map's middle is: Hypixel maps are built around (0, 0) and every base faces it. */
    private fun lookAtMid(maxStep: Float = 8f) {
        val p = mc.thePlayer ?: return
        BwAim.lookAt(Vec3(0.0, p.posY + p.eyeHeight, 0.0), maxStep)
    }

    private var genWalkTarget: BlockPos? = null
    private var backingSince = 0L
    private var lastBackPos: Vec3? = null
    private var stillSince = 0L

    /**
     * Find our generator.
     * 1. Look for the iron / gold it drops (it starts within a second or two): that's exactly where it is.
     *    Walk onto it (the walker sneaks near edges, so it can't fall off).
     * 2. No drops seen after a few seconds: do it like the reference bot, face the middle and back into it
     *    until iron / gold gets picked up, but SNEAKING the whole time so a map with nothing behind the
     *    generator can't walk us off the island. Stop if we stop moving (we're at an edge).
     */
    private fun findGenerator() {
        val p = mc.thePlayer
        val now = System.currentTimeMillis()
        if (genSearchStart == 0L) {
            genSearchStart = now
            resourcesAtStart = resources()
            genWalkTarget = null
            backingSince = 0L
            lastBackPos = null
        }
        // picked something up: we're standing on it
        if (resources() > resourcesAtStart) {
            saveGenerator(BwWorld.feet(), "picked up resources")
            return
        }
        // 1) the drops show where it is (look around where we stand: the game-start spot is the lobby box)
        val s = BwWorld.feet()
        if (genWalkTarget == null) {
            val v = Vec3(s.x + 0.5, s.y.toDouble(), s.z + 0.5)
            val item = BwWorld.nearestItem("ingotIron", v, 20.0) ?: BwWorld.nearestItem("ingotGold", v, 20.0)
            if (item != null && Math.abs(item.posY - p.posY) < 4) {
                genWalkTarget = BlockPos(item.posX, item.posY, item.posZ)
                Movement.clearAll()
                DebugLog.event("bedwars: generator drops seen at $genWalkTarget, walking there")
            }
        }
        val target = genWalkTarget
        if (target != null) {
            Navigator.goTo(target, 0.5, false)
            when (Navigator.tick()) {
                Navigator.Status.ARRIVED -> saveGenerator(target, "walked onto the drops")
                Navigator.Status.STUCK -> saveGenerator(target, "drops (couldn't step right onto them)")
                else -> {}
            }
            if (now - genSearchStart > 15000) saveGenerator(target, "drops (timeout)")
            return
        }
        // 2) nothing dropped yet: wait a moment, then back up carefully
        lookAtMid()
        if (now - genSearchStart < 2500) return
        if (backingSince == 0L) {
            backingSince = now
            stillSince = now
            DebugLog.event("bedwars: no generator drops seen, backing up (sneaking)")
        }
        Movement.stopSprinting()
        Movement.startSneaking() // can't walk off an edge while sneaking
        Movement.startBackward()
        val pos = Vec3(p.posX, p.posY, p.posZ)
        val last = lastBackPos
        if (last == null || last.distanceTo(pos) > 0.05) stillSince = now
        lastBackPos = pos
        // stopped moving (edge / wall), or backing up for too long: give up and take where we are
        if (now - stillSince > 1200 || now - backingSince > 6000) {
            Movement.clearAll()
            val g = generatorFromItems(BwWorld.feet())
            if (g != null) {
                genWalkTarget = g // drops showed up meanwhile: walk there
                return
            }
            saveGenerator(BwWorld.feet(), "best guess (no drops seen)")
        }
    }

    private fun saveGenerator(g: BlockPos, how: String) {
        Movement.clearAll()
        Navigator.stop()
        generator = g
        // the game-start position is the waiting box high above the map: look for the beds from down here
        spawn = BwWorld.feet()
        scan = BwWorld.BedScan(g, 140, 24)
        ChatUtils.info("Bed Wars: generator saved at ${g.x}, ${g.y}, ${g.z}")
        DebugLog.event("bedwars: generator at $g ($how)")
        go(Step.SCAN)
    }

    /** Fallback: where iron / gold ingots lie on the ground near our base. */
    private fun generatorFromItems(near: BlockPos): BlockPos? {
        val v = Vec3(near.x + 0.5, near.y.toDouble(), near.z + 0.5)
        val item = BwWorld.nearestItem("ingotIron", v, 25.0) ?: BwWorld.nearestItem("ingotGold", v, 25.0) ?: return null
        val g = BlockPos(item.posX, item.posY, item.posZ)
        if (generator == null) generator = g
        return g
    }

    /** Ground all around us (a small step or hop can't drop us into the void). */
    private fun safeAround(): Boolean {
        val f = BwWorld.feet()
        for (dx in -1..1) for (dz in -1..1) if (!BwWorld.solid(f.add(dx, -1, dz))) return false
        return true
    }

    private var shopTripStart = 0L
    private var lootTrip = false
    private var sortStart = 0L
    private fun sortStartOrNow(): Long { if (sortStart == 0L) sortStart = System.currentTimeMillis(); return sortStart }
    private var lastLootCheck = 0L

    /**
     * Plenty of iron / gold (a kill hands you theirs) and an item shop close by (any team's works): go spend
     * it, then carry on.
     */
    private var lootCooldownUntil = 0L
    private fun lootShopping(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastLootCheck < 2000) return false
        lastLootCheck = now
        if (step != Step.TO_BED && step != Step.HUNT && step != Step.BREAK_BED) return false
        if (step == Step.BREAK_BED && targetBed != null && BwWorld.isBed(targetBed!!)) return false
        val iron = BwWorld.count("ingotIron")
        val gold = BwWorld.count("ingotGold")
        if (iron < 24 && gold < 7) return false
        val p = mc.thePlayer
        val keeper = BwWorld.itemShop(Vec3(p.posX, p.posY, p.posZ), 30.0) ?: return false
        // only if something on the list is actually affordable and still wanted
        if (now < lootCooldownUntil) return false
        if (shoppingList().none { !it.enough() && !Shop.skipped(it.name) && iron >= it.iron && gold >= it.gold }) return false
        lootCooldownUntil = now + 45000
        DebugLog.event("bedwars: $iron iron / $gold gold and a shop ${"%.0f".format(p.getDistanceToEntity(keeper))} blocks away, going to spend it")
        lootTrip = true
        Navigator.stop()
        go(Step.TO_SHOP)
        return true
    }
    private var blockedSince = 0L
    private var sidestepUntil = 0L
    private var sidestepLeft = false
    private var shopDirect = false

    /**
     * Walk to the item shop the way the reference bot does: look at the shopkeeper and sprint straight at it,
     * hopping over anything low. No mining (the map can't be broken) and no L-shaped path. If something
     * taller blocks the way, sidestep for a moment; near an edge, sneak so we can't walk off the island.
     */
    private fun toShop() {
        val s = spawn ?: return
        val p = mc.thePlayer
        val now = System.currentTimeMillis()
        val g = generator ?: s
        val keeper = if (lootTrip) BwWorld.itemShop(Vec3(p.posX, p.posY, p.posZ), 45.0)
                     else BwWorld.itemShop(Vec3(g.x + 0.5, g.y.toDouble(), g.z + 0.5), 35.0)
        if (keeper == null) {
            DebugLog.event("bedwars: no item shop found, going without shopping")
            go(nextTarget())
            return
        }
        if (shopTripStart == 0L) {
            shopTripStart = now
            blockedSince = 0L
            shopDirect = false
            Navigator.stop()
            DebugLog.event("bedwars: walking to the item shop (${"%.1f".format(p.getDistanceToEntity(keeper))} blocks)")
        }
        val dist = p.getDistanceToEntity(keeper)
        // close enough to right-click it (the shop keeps clicking until it opens)
        if (dist <= 3.2f || (now - shopTripStart > 15000 && dist <= 5f)) {
            shopTripStart = 0L
            Navigator.stop()
            Movement.clearAll()
            Shop.start(shoppingList(), keeper)
            go(Step.SHOPPING)
            return
        }
        if (now - shopTripStart > 15000) {
            shopTripStart = 0L
            Movement.clearAll()
            DebugLog.event("bedwars: couldn't reach the item shop (${"%.1f".format(dist)} blocks away)")
            go(nextTarget())
            return
        }

        // a planned path around whatever's in the way; straight at it only if that fails
        if (!shopDirect) {
            Navigator.goTo(BlockPos(keeper.posX, keeper.posY, keeper.posZ), 2.6, false)
            if (Navigator.tick() == Navigator.Status.STUCK) {
                shopDirect = true
                DebugLog.event("bedwars: no path to the shop, walking straight at it")
            }
            return
        }
        BwAim.lookAt(Vec3(keeper.posX, keeper.posY + keeper.eyeHeight, keeper.posZ), 25f)
        val f = BwWorld.feet()
        val ahead = f.offset(p.horizontalFacing)

        // edge ahead: stop rather than walk off (no crouch-walking)
        val edge = !BwWorld.solid(ahead.down()) && !BwWorld.solid(ahead.down(2))
        Movement.stopSneaking()
        Movement.startSprinting()
        if (edge) Movement.stopForward() else Movement.startForward()

        // something in the way: hop a 1-block step, sidestep anything taller
        val blocked = BwWorld.solid(ahead) || BwWorld.solid(ahead.up())
        if (blocked) {
            if (blockedSince == 0L) blockedSince = now
            if (p.onGround && !BwWorld.solid(ahead.up()) && !BwWorld.solid(ahead.up(2))) Movement.singleJump(RandomUtils.randomIntInRange(120, 180))
            if (now - blockedSince > 700 && now > sidestepUntil) {
                sidestepLeft = !sidestepLeft
                sidestepUntil = now + RandomUtils.randomIntInRange(500, 800)
                DebugLog.event("bedwars: blocked on the way to the shop, sidestepping ${if (sidestepLeft) "left" else "right"}")
            }
        } else {
            blockedSince = 0L
        }
        if (now < sidestepUntil && !edge) {
            if (sidestepLeft) { Movement.stopRight(); Movement.startLeft() } else { Movement.stopLeft(); Movement.startRight() }
        } else {
            Movement.clearLeftRight()
        }
    }

    /**
     * 4v4v4v4: the bridges are long and the beds are usually covered (wool, wood, end stone), so: enough wool
     * to reach a base, a sword, a pickaxe for end stone; then shears / an axe and more wool if there's iron left.
     */
    private fun shoppingList(): List<Shop.Want> = listOf(
        Shop.Want("Wool", "Blocks", 4) { BwWorld.blockCount() >= 64 },
        Shop.Want("Stone Sword", "Melee", 10) { BwWorld.has("swordStone") || BwWorld.has("swordIron") || BwWorld.has("swordDiamond") },
        // tools are cheap and you keep them after dying: a pickaxe (end stone) and an axe (wood) first
        Shop.Want("Pickaxe", "Tools", 10) { BwWorld.has("pickaxe") },
        Shop.Want("Axe", "Tools", 10) { BwWorld.has("hatchet") },
        // the bridge to the next base is long (~100+ blocks in 4v4v4v4)
        Shop.Want("Wool", "Blocks", 4) { BwWorld.blockCount() >= maxOf(96, wantBlocks) },
        // most bed defences are wool: shears cut it in a moment (and you keep them after dying)
        Shop.Want("Shears", "Tools", 20) { BwWorld.has("shears") },
        // gold: iron armour (permanent) first, then golden apples to eat in fights, then an iron sword
        // TNT before armour when we're going for a bed and there's a bed left to go for (8 gold)
        Shop.Want("TNT", "Utility", 0, 8) { BwWorld.count("tnt") >= 1 || !tntWorthIt() },
        Shop.Want("Iron Armor", "Armor", 0, 12) { wearing("bootsIron") || wearing("bootsDiamond") },
        Shop.Want("Golden Apple", "Utility", 0, 3) { BwWorld.count("appleGold") >= 2 },
        // opens a bed's defence in one go
        Shop.Want("TNT", "Utility", 0, 8) { BwWorld.count("tnt") >= 1 }, // 8 gold in 4v4v4v4
        Shop.Want("Iron Sword", "Melee", 0, 7) { BwWorld.has("swordIron") || BwWorld.has("swordDiamond") },
        // tool tiers (wooden -> iron -> gold -> diamond; one tier is lost on death): the next tier costs
        // 10 iron, then 3 gold, then 6 gold. The shop's own price text decides; maxed ones get skipped.
        Shop.Want("Pickaxe", "Tools", 0, 3) { BwWorld.has("pickaxeDiamond") },
        // later, with iron to spare: chainmail, more blocks
        Shop.Want("Wool", "Blocks", 4) { BwWorld.blockCount() >= maxOf(128, wantBlocks) },
        // emeralds (from kills / the middle): diamond armour
        Shop.Want("Diamond Armor", "Armor", 0, 0, 6) { wearing("bootsDiamond") },
        Shop.Want("Chainmail", "Armor", 24) { wearing("bootsChain") || wearing("bootsIron") || wearing("bootsDiamond") },
        Shop.Want("Wool", "Blocks", 4) { BwWorld.blockCount() >= 192 }
    )

    /** Worth carrying TNT: an enemy bed still standing to go for. */
    private fun tntWorthIt(): Boolean = (enemyBeds - goneBeds).any { !BwScoreboard.bedGone(it) }

    private fun wearing(kind: String): Boolean {
        val boots = mc.thePlayer?.inventory?.armorInventory?.get(0) ?: return false
        return boots.unlocalizedName.contains(kind)
    }

    private var moreBlocksTrips = 0
    private var tntWait = 0
    private var lastPaperQueue = 0L
    private var tossUntil = 0L
    private var tossNextAt = 0L
    private var tossAim: Vec3? = null
    private val badTossDirs = HashMap<Int, Long>()
    private var lastTossAt = 0L
    private var lastTossDir = -1
    private var bestDir = -1
    private var tossPauseUntil = 0L
    private var lastTossPos: BlockPos? = null

    /**
     * Dying hands everything we carry to whoever killed us - diamonds and emeralds included. So as soon as we
     * have some away from home (and nothing's going on - no fight, nobody close), throw them: to a teammate
     * within 8 blocks if there is one, otherwise out over the void (gone, but never theirs).
     * Opens our inventory and drops the stacks (Ctrl+Q style) while looking that way.
     */
    private fun tossGems(): Boolean {
        val p = mc.thePlayer
        val now = System.currentTimeMillis()
        val c = p.inventoryContainer
        fun gemSlots() = (9..44).filter { val st = c.inventorySlots[it].stack; st != null && (st.item == net.minecraft.init.Items.diamond || st.item == net.minecraft.init.Items.emerald) }
        if (now < tossUntil) {
            val aim = tossAim
            if (aim != null) BwAim.lookAt(aim, 30f)
            if (mc.currentScreen !is net.minecraft.client.gui.inventory.GuiInventory) {
                if (BwActions.lookingAt(aim ?: return true, 12.0)) mc.displayGuiScreen(net.minecraft.client.gui.inventory.GuiInventory(p))
                return true
            }
            if (now < tossNextAt) return true
            val slot = gemSlots().firstOrNull()
            if (slot == null) { p.closeScreen(); tossUntil = 0L; return false }
            mc.playerController.windowClick(c.windowId, slot, 1, 4, p) // drop the whole stack
            tossNextAt = now + RandomUtils.randomIntInRange(120, 220)
            return true
        }
        if (step == Step.SHOPPING || step == Step.SORT || step == Step.DEAD || !p.onGround) return false
        if (now < tossPauseUntil) return false
        val slots = gemSlots()
        if (slots.isEmpty()) return false
        val home = spawn
        if (home != null && p.getDistanceSq(home) < 20.0 * 20.0) return false // at home: the ender chest takes them
        // right away, but never in the middle of something: no fight, nobody within 12 blocks, not bridging
        if (fighting || chasing || retreating || towering || Navigator.isBridging() || step == Step.BREAK_BED) return false
        val e = opponent()
        if (e != null && p.getDistanceToEntity(e) < 12f) return false
        // a teammate close by?
        val mate = mc.theWorld.playerEntities.filter { it !== p && sameArmorColor(p, it) && it.getDistanceToEntity(p) < 8f }
            .minByOrNull { it.getDistanceToEntity(p) }
        val aim: Vec3 = if (mate != null) Vec3(mate.posX, mate.posY + 1.0, mate.posZ) else {
            // a direction where a throw really goes into the void: the way is clear (nothing at feet, head or
            // above-head height for 4 blocks - a wall there bounced them right back to us) and there's nothing
            // at all under where they land (2-5 blocks out, all the way down)
            val eyes = BwWorld.eyes()
            var best: Vec3? = null
            var bestScore = -1
            val start = RandomUtils.randomIntInRange(0, 15)
            for (k0 in 0 until 16) {
                val k = (k0 + start) % 16
                if (badTossDirs[k] ?: 0L > now) continue
                val a = Math.toRadians(k * 22.5)
                val sx = -Math.sin(a); val sz = Math.cos(a)
                val clear = (1..4).all { d ->
                    val b = BlockPos(p.posX + sx * d, p.posY + 0.1, p.posZ + sz * d)
                    !BwWorld.solid(b) && !BwWorld.solid(b.up()) && !BwWorld.solid(b.up(2))
                }
                if (!clear) continue
                val voidCount = (2..5).count { d ->
                    val b = BlockPos(p.posX + sx * d, p.posY - 0.5, p.posZ + sz * d)
                    (0..b.y).none { BwWorld.solid(b.down(it)) }
                }
                if (voidCount < 3) continue
                val target = Vec3(p.posX + sx * 4, p.posY + 2.2, p.posZ + sz * 4) // a little up: they fly further
                if (mc.theWorld.rayTraceBlocks(eyes, target) != null) continue
                if (voidCount > bestScore) { bestScore = voidCount; best = target; bestDir = k }
            }
            best ?: return false // no clear drop into the void here and no teammate: keep them for now
        }
        // they came straight back (bounced off something, or we walked over them): that way doesn't work, and
        // give it a rest for a bit
        val ltp = lastTossPos
        if (now - lastTossAt < 12000 && mate == null && ltp != null && p.getDistanceSq(ltp) < 5.0 * 5.0) {
            badTossDirs[lastTossDir] = now + 120000
            tossPauseUntil = now + 20000
            DebugLog.event("bedwars: the diamonds/emeralds came back, not throwing that way again")
            return false
        }
        val n = slots.sumOf { c.inventorySlots[it].stack.stackSize }
        lastTossAt = now
        lastTossDir = bestDir
        lastTossPos = p.position
        DebugLog.event("bedwars: throwing $n diamonds/emeralds ${if (mate != null) "to ${mate.name}" else "into the void"}")
        tossAim = aim
        tossUntil = now + 2500
        tossNextAt = now + 250
        Navigator.stop()
        Movement.clearAll()
        return true
    }
    private var fireballLogged: net.minecraft.entity.Entity? = null

    /**
     * Someone's fireball flying at us (within ~8 blocks, heading our way, not ours): turn onto it - aiming a
     * little ahead of it - and hit it once it's in reach and under the crosshair. A hit fireball flies off the
     * way we hit it (back at them).
     */
    private fun deflectFireball(): Boolean {
        val p = mc.thePlayer
        var fb: net.minecraft.entity.projectile.EntityFireball? = null
        var bestD = 8.0 * 8.0
        for (e in mc.theWorld.loadedEntityList) {
            if (e !is net.minecraft.entity.projectile.EntityFireball || e.isDead) continue
            if (e.shootingEntity === p) continue
            val d = e.getDistanceSqToEntity(p)
            if (d > bestD) continue
            // moving toward us?
            val vx = e.posX - e.prevPosX; val vy = e.posY - e.prevPosY; val vz = e.posZ - e.prevPosZ
            val tx = p.posX - e.posX; val ty = p.posY + 1.0 - e.posY; val tz = p.posZ - e.posZ
            if (vx * tx + vy * ty + vz * tz <= 0) continue
            bestD = d; fb = e
        }
        val f = fb ?: return false
        if (fireballLogged !== f) { fireballLogged = f; DebugLog.event("bedwars: fireball coming at us (${"%.1f".format(Math.sqrt(bestD))} blocks), hitting it back") }
        val eyes = BwWorld.eyes()
        // where it'll be next tick
        val aim = Vec3(f.posX + (f.posX - f.prevPosX), f.posY + f.height / 2 + (f.posY - f.prevPosY), f.posZ + (f.posZ - f.prevPosZ))
        val reach = eyes.distanceTo(Vec3(f.posX, f.posY + f.height / 2, f.posZ))
        val mo = mc.objectMouseOver
        // hit it with last tick's aim if it's under the crosshair, then keep the aim on it
        if (reach <= 3.6 && mo != null && mo.entityHit === f) {
            if (!BwWorld.hold("sword")) BwWorld.hold("pickaxe")
            p.swingItem()
            mc.playerController.attackEntity(p, f)
        }
        BwAim.lookAt(aim, 40f)
        return reach <= 4.5 // close: this is all we do this tick (further off, carry on while turning onto it)
    }
    private var ownBedGoneAt = 0L
    /** How often we died on the way to (or at) each enemy bed: after two, another bed is the better bet. */
    private val bedDeaths = HashMap<BlockPos, Int>()

    // ------------------------------------------------------------------ diamonds & emeralds
    /** Diamond / emerald generators, found by their floating "Diamond" / "Emerald" name tags. */
    private val gemGens = HashMap<Long, Boolean>() // pos -> is emerald
    private val gemVisited = HashMap<Long, Long>()
    private var gemScanAt = 0L
    private var gemTarget: BlockPos? = null
    private var gemItem: net.minecraft.entity.item.EntityItem? = null
    private var gemReturn = Step.COLLECT
    private var gemStart = 0L

    private fun scanGemGens() {
        val now = System.currentTimeMillis()
        if (now - gemScanAt < 2000) return
        gemScanAt = now
        for (e in mc.theWorld.loadedEntityList) {
            if (e !is net.minecraft.entity.item.EntityArmorStand || !e.hasCustomName()) continue
            val n = ChatUtils.removeFormatting(e.customNameTag)
            val em = n.contains("Emerald", true)
            if (!em && !n.contains("Diamond", true)) continue
            // the generator's top block is a few blocks under its name tag
            var b = BlockPos(e.posX, e.posY, e.posZ)
            for (k in 0..6) { if (BwWorld.solid(b.down())) break; b = b.down() }
            if (!BwWorld.solid(b.down())) continue
            if (gemGens.keys.none { BlockPos.fromLong(it).distanceSq(b) < 16.0 }) {
                gemGens[b.toLong()] = em
                DebugLog.event("bedwars: ${if (em) "emerald" else "diamond"} generator at $b")
            }
        }
    }

    /**
     * Start a quick detour for diamonds / emeralds: ones lying within ~35 blocks (any generator, or dropped), or -
     * from home - the nearest diamond generator now and then. Not mid-fight, not with an enemy close, not while
     * breaking a bed / shopping / dead / defending.
     */
    private fun gemTrip(): Boolean {
        if (step == Step.GEMS) return false
        if (step !in setOf(Step.COLLECT, Step.TO_BED, Step.HUNT, Step.HOME)) return false
        if (fighting || chasing || retreating || towering) return false
        val p = mc.thePlayer
        scanGemGens()
        val e = opponent()
        if (e != null && p.getDistanceToEntity(e) < 12f) return false
        if (Navigator.isBridging()) return false
        // gens sit on their own islands: only with blocks to get there and back
        if (BwWorld.blockCount() < 32) return false
        val now = System.currentTimeMillis()
        // gems lying close by
        val here = Vec3(p.posX, p.posY, p.posZ)
        // rushing (to a bed / hunting): only ones right by our way; from home: further
        val range = if (step == Step.COLLECT || step == Step.HOME) 30.0 else 12.0
        val item = BwWorld.nearestItem("emerald", here, range) ?: BwWorld.nearestItem("diamond", here, range)
        if (item != null && abs(item.posY - p.posY) < 12) {
            startGems(BlockPos(item.posX, item.posY, item.posZ), item, "${item.entityItem.displayName} lying ${"%.0f".format(p.getDistanceToEntity(item))} blocks away")
            return true
        }
        // from home: the nearest diamond generator every ~70 s (they pile up there)
        if (step == Step.COLLECT) {
            val home = spawn ?: return false
            val gen = gemGens.keys.map { BlockPos.fromLong(it) }.filter { it.distanceSq(home) < 55.0 * 55.0 }
                .filter { now - (gemVisited[it.toLong()] ?: 0L) > 70000 }.minByOrNull { it.distanceSq(home) } ?: return false
            gemVisited[gen.toLong()] = now
            startGems(gen, null, "diamond generator run")
            return true
        }
        return false
    }

    private fun startGems(at: BlockPos, item: net.minecraft.entity.item.EntityItem?, why: String) {
        gemReturn = if (step == Step.GEMS) gemReturn else step
        gemTarget = at
        gemItem = item
        gemStart = System.currentTimeMillis()
        DebugLog.event("bedwars: getting gems ($why)")
        go(Step.GEMS)
    }

    private fun gems() {
        val t = gemTarget ?: run { go(gemReturn); return }
        val now = System.currentTimeMillis()
        val it0 = gemItem
        val p = mc.thePlayer
        // picked up / gone, or taking too long: back to what we were doing
        val itemGone = it0 != null && (it0.isDead || !mc.theWorld.loadedEntityList.contains(it0))
        val atGen = it0 == null && Navigator.distTo(t) < 1.2
        if (itemGone || now - gemStart > 15000) {
            // more lying around right here? get those too
            val more = BwWorld.nearestItem("emerald", Vec3(p.posX, p.posY, p.posZ), 6.0) ?: BwWorld.nearestItem("diamond", Vec3(p.posX, p.posY, p.posZ), 6.0)
            if (more != null && now - gemStart < 15000) { gemItem = more; gemTarget = BlockPos(more.posX, more.posY, more.posZ); return }
            Navigator.stop(); go(gemReturn); return
        }
        if (atGen) {
            // on the generator: wait for what's there to be picked up (a few seconds), then go
            Movement.clearAll()
            if (now - gemStart > 5000 || BwWorld.nearestItem("diamond", Vec3(p.posX, p.posY, p.posZ), 2.5) == null &&
                BwWorld.nearestItem("emerald", Vec3(p.posX, p.posY, p.posZ), 2.5) == null) { Navigator.stop(); go(gemReturn) }
            return
        }
        Navigator.goTo(t, 0.6, true)
        val st = Navigator.tick()
        if (st == Navigator.Status.STUCK || st == Navigator.Status.NO_BLOCKS) { Navigator.stop(); go(gemReturn) }
    }
    private var lastHotbarCheck = 0L
    private var sortThenCollect = false
    private var tntWaitLog = 0L

    /**
     * Don't set off on a long bridge with a handful of blocks (it runs out halfway and stands in the void):
     * with fewer than ~96 blocks, collect a bit more iron and buy more wool first (at most twice in a row).
     */
    private var wantBlocks = 96

    /**
     * How many blocks the next rush needs: plan the route to the next bed and count its bridged steps (plus a
     * margin), at least 64 and at most 192.
     */
    private fun blocksForRush(): Int {
        val step = nextTarget()
        val bed = targetBed
        if (step != Step.TO_BED || bed == null) return 64
        val need = Navigator.estimateBlocks(bed)
        // (a bridge that's already there needs few: don't stand at the generator for 20 s for 64 blocks we won't use)
        val want = if (need < 0) 128 else (need + 16).coerceIn(32, 192)
        DebugLog.event("bedwars: the route to $bed needs about $need blocks, want $want")
        return want
    }

    /** Iron needed to buy wool up to [blocks] (and a stone sword if we have none). */
    private fun ironFor(blocks: Int): Int {
        val wool = ((blocks - BwWorld.blockCount() + 15) / 16).coerceAtLeast(0) * 4
        val sword = if (BwWorld.has("swordStone") || BwWorld.has("swordIron") || BwWorld.has("swordDiamond")) 0 else 10
        return wool + sword
    }

    /**
     * Don't set off on a bridge we can't finish (it runs out halfway and stands in the void): if the route
     * needs more blocks than we have, collect the iron for all of them at once and buy them (at most twice).
     */
    private fun afterShopping() {
        val blocks = BwWorld.blockCount()
        wantBlocks = blocksForRush()
        DebugLog.event("bedwars: shopping done ($blocks blocks, want $wantBlocks)")
        if (lootTrip) {
            lootTrip = false
            go(nextTarget())
            return
        }
        if (blocks < wantBlocks - 8 && moreBlocksTrips < 2) {
            moreBlocksTrips++
            val needIron = ironFor(wantBlocks)
            collectUntilIron = BwWorld.count("ingotIron") + needIron
            DebugLog.event("bedwars: only $blocks blocks, collecting $needIron more iron for wool first")
            go(Step.COLLECT)
            return
        }
        moreBlocksTrips = 0
        go(nextTarget())
    }

    /** Next enemy bed that's still standing, or hunt players. */
    private fun nextTarget(): Step {
        val s = spawn
        for (b in enemyBeds) if (BwScoreboard.bedGone(b)) goneBeds.add(b) // the sidebar says it's broken
        enemyBeds.removeAll { it in goneBeds }
        // nearest, but a bed we keep dying at counts as much further away (someone's guarding that side)
        targetBed = if (s != null) enemyBeds.minByOrNull { Navigator.distTo(it) + 70.0 * ((bedDeaths[it] ?: 0) / 2) } else enemyBeds.firstOrNull()
        return if (targetBed != null) Step.TO_BED else Step.HUNT
    }

    private fun toBed() {
        var bed = targetBed ?: run { go(nextTarget()); return }
        if (BwWorld.isBed(bed)) seenBeds.add(bed)
        // a guessed spot: snap to the real bed as soon as it's loaded. Look wide (the guess can be off by a
        // whole island on an odd map), about once a second while we're on the way
        val nowMs = System.currentTimeMillis()
        if (bed !in seenBeds && !BwWorld.isBed(bed) && Navigator.distTo(bed) < 90 && nowMs - lastBedLook > 1000) {
            lastBedLook = nowMs
            val real = refineBed(bed, 28)
            if (real != null && real != bed) {
                DebugLog.event("bedwars: bed guess $bed -> real bed $real")
                enemyBeds.remove(bed)
                enemyBeds.add(real)
                targetBed = real
                bed = real
                seenBeds.add(real)
            }
            // close enough that the whole area is loaded and still no bed block: it's been broken already
            if (real == null && Navigator.distTo(bed) < 40 && mc.theWorld.isBlockLoaded(bed)) {
                DebugLog.event("bedwars: no bed at $bed any more (already broken), next target")
                goneBeds.add(bed)
                go(nextTarget())
                return
            }
        }
        // a bed we SAW that's gone now (someone else broke it): next one. A guess we can't see is NOT gone:
        // it may just be covered by its defence (we find out when we get there and dig)
        if (BwScoreboard.bedGone(bed)) {
            DebugLog.event("bedwars: the scoreboard says the bed at $bed is gone, next target")
            goneBeds.add(bed)
            Navigator.stealth = false
            go(nextTarget())
            return
        }
        // sneak right at their bed (breaking the defence): the name tag can't be seen through blocks
        val nearEnemy = opponent()?.let { it.getDistanceToEntity(mc.thePlayer) < 10f } ?: false
        val sneakNow = false // crouch only while digging the defence (breakBed), not walking / fighting
        if (sneakNow != Navigator.stealth) {
            Navigator.stealth = sneakNow
            if (sneakNow) DebugLog.event("bedwars: at their bed, crouching (name tag hidden)")
        }
        if (bed in seenBeds && mc.theWorld.isBlockLoaded(bed) && !BwWorld.isBed(bed)) {
            ChatUtils.info("Bed Wars: that bed is gone already")
            goneBeds.add(bed)
            go(nextTarget())
            return
        }
        // someone waiting at the end of our bridge to knock us off: build up above them first
        if (towerAbove()) return
        Navigator.goTo(bed, 2.5, true)
        when (Navigator.tick()) {
            Navigator.Status.ARRIVED -> go(Step.BREAK_BED)
            Navigator.Status.NO_BLOCKS -> {
                ChatUtils.info("Bed Wars: out of blocks, going home for more")
                go(Step.HOME)
            }
            Navigator.Status.STUCK -> {
                if (++stuckCount % 2 == 1) Movement.singleJump(150)
            }
            else -> {}
        }
    }

    private var lastBedLook = 0L
    private var tntBed: BlockPos? = null
    private var tntPlacedAt = 0L
    private var tntBack: BlockPos? = null

    /**
     * Place TNT against the defence in front of the bed (on Hypixel it lights itself), get clear for its fuse,
     * then carry on digging what's left. True while busy with it.
     */
    /**
     * TNT on a bed's defence (how players do it): Hypixel TNT lights itself as soon as it's placed and goes off a
     * few seconds later. It blows wool and wood (and weaker stuff) open but does nothing through glass (blast
     * proof - an outer glass layer protects everything behind it) or obsidian. So: glass outside -> break the
     * glass by hand first (it's quick), obsidian -> no TNT. Put it right against the defence next to the bed,
     * back off at least 5.5 blocks along the way we came (onto blocks we stood on - not toward the void, the blast
     * knocks you), wait until the lit TNT is actually gone, then go back in and finish the bed with tools.
     */
    private fun tntStep(bed: BlockPos, obstacle: BlockPos?): Boolean {
        val now = System.currentTimeMillis()
        val p = mc.thePlayer
        if (tntPlacedAt != 0L) {
            val spot = tntSpot
            val lit = spot != null && mc.theWorld.loadedEntityList.any {
                it is net.minecraft.entity.item.EntityTNTPrimed && it.getDistanceSq(spot) < 6.0 * 6.0
            }
            if (lit) tntSeenLit = true
            // gone off (we saw it lit and now it's gone), or it's been long enough either way
            if ((tntSeenLit && !lit && now - tntPlacedAt > 800) || now - tntPlacedAt > 6000) {
                tntPlacedAt = 0L
                Navigator.stop()
                Movement.clearAll()
                DebugLog.event("bedwars: TNT went off, back to the bed")
                return false
            }
            val back = tntBack
            if (back != null && Navigator.distTo(back) > 0.8) {
                Navigator.goTo(back, 0.8, false)
                Navigator.tick()
            } else { Navigator.stop(); Movement.clearAll() } // wait there
            return true
        }
        if (obstacle == null || BwWorld.isBed(obstacle) || tntBed == bed || !BwWorld.has("tnt")) return false
        if (!canBreak(obstacle)) return false
        val blk = BwWorld.block(obstacle)
        if (blk == net.minecraft.init.Blocks.glass || blk == net.minecraft.init.Blocks.stained_glass ||
            blk == net.minecraft.init.Blocks.obsidian) return false // TNT can't get through these: dig / skip
        // somewhere to run to first: a spot we stood on 5.5+ blocks from here (the way we came in)
        val run = trail.lastOrNull { it.distanceSq(obstacle) >= 5.5 * 5.5 && BwWorld.solid(it.down()) } ?: return false
        val face = BwActions.faceToward(obstacle)
        val spot = obstacle.offset(face)
        val f = BwWorld.feet()
        if (BwWorld.solid(spot) || spot == f || spot == f.up()) return false
        if (!BwWorld.hold("tnt")) return false
        val hit = Vec3(obstacle.x + 0.5 + face.frontOffsetX * 0.5, obstacle.y + 0.5 + face.frontOffsetY * 0.5, obstacle.z + 0.5 + face.frontOffsetZ * 0.5)
        BwAim.lookAt(hit, 30f)
        val mo = mc.objectMouseOver
        if (mo != null && mo.blockPos == obstacle && mo.sideHit == face) {
            if (mc.playerController.onPlayerRightClick(p, mc.theWorld, p.heldItem, obstacle, face, mo.hitVec)) {
                p.swingItem()
                tntBed = bed
                tntPlacedAt = now
                tntSpot = spot
                tntSeenLit = false
                tntBack = run
                DebugLog.event("bedwars: TNT placed against ${blk.localizedName} at $obstacle, backing off to $run")
            }
        }
        return true
    }
    private var tntSpot: BlockPos? = null
    private var tntSeenLit = false
    /** Where we've stood lately (newest last): a safe way back out. */
    private val trail = ArrayList<BlockPos>()
    private var repositionTo: BlockPos? = null
    private var sideIndex = 0
    private var obstaclePos: BlockPos? = null
    private var obstacleSince = 0L

    private fun breakBed() {
        val bed = targetBed ?: run { go(nextTarget()); return }
        val p = mc.thePlayer
        val now = System.currentTimeMillis()
        if (BwWorld.isBed(bed)) seenBeds.add(bed)
        if (!BwWorld.isBed(bed)) {
            val real = refineBed(bed)
            if (real != null && real != bed) {
                DebugLog.event("bedwars: the bed is at $real (not $bed)")
                enemyBeds.remove(bed); enemyBeds.add(real)
                targetBed = real
                seenBeds.add(real)
                return
            }
            // no bed block anywhere near (the client knows every block, covered or not): it's already broken -
            // by us or anyone else. Nothing to dig for.
            if (real == null && mc.theWorld.isBlockLoaded(bed) && bed !in seenBeds) {
                DebugLog.event("bedwars: no bed at $bed any more (already broken), next target")
                goneBeds.add(bed)
                Movement.clearAll()
                go(nextTarget())
                return
            }
            if (bed in seenBeds) {
                ChatUtils.info("Bed Wars: bed broken!")
                DebugLog.event("bedwars: broke the bed at $bed")
                goneBeds.add(bed)
                Movement.clearAll()
                repositionTo = null
                go(nextTarget())
                return
            }
            // never saw a bed here: it's probably buried in its defence. Dig the defence around the spot
            val cover = coverAround(bed)
            if (cover != null && BwActions.floorWithDropBelow(cover)) { nextSide(bed); return }
            if (cover != null && Navigator.distTo(bed) <= 4.5) {
                BwActions.mine(cover)
                return
            }
            if (cover == null) {
                DebugLog.event("bedwars: no bed and no defence at $bed: it's gone")
                goneBeds.add(bed)
                go(nextTarget())
                return
            }
        }
        // moving to another side of the bed (this side was blocked by something we can't break)
        val r = repositionTo
        if (r != null) {
            Navigator.goTo(r, 0.8, true)
            val st = Navigator.tick()
            if (st != Navigator.Status.MOVING) {
                repositionTo = null
                obstaclePos = null
                if (st == Navigator.Status.NO_BLOCKS) go(Step.HOME)
            }
            return
        }
        if (Navigator.distTo(bed) > 4.0) {
            go(Step.TO_BED)
            return
        }
        // the bed is above us: tower up next to it
        if (bed.y > BwWorld.feet().y + 1 && BwWorld.blockCount() > 0) {
            Movement.clearAll()
            BwActions.pillarUp()
            return
        }
        // out of reach (too high / low / far): step closer first
        val eyeDist = BwWorld.eyes().distanceTo(BwWorld.center(bed))
        if (eyeDist > 4.4) {
            Navigator.goTo(bed, 1.2, true)
            if (Navigator.tick() == Navigator.Status.STUCK) nextSide(bed)
            return
        }
        Navigator.stop()
        // dig through whatever covers it (wool, wood, end stone...), then the bed itself
        val obstacle = BwActions.firstObstacle(bed)
        val mineAt = if (obstacle != null && !BwWorld.isBed(obstacle)) obstacle else (obstacle ?: bed)
        // the way in is through the block we're standing on, with a fall under it: step off it to another
        // side of the bed instead of digging our own floor out
        if (BwActions.floorWithDropBelow(mineAt)) {
            DebugLog.event("bedwars: the way to the bed is through our own floor (drop below), trying another side")
            Movement.clearAll()
            nextSide(bed)
            return
        }
        if (!BwWorld.isBed(mineAt) && !canBreak(mineAt)) {
            // part of the map (or not theirs): don't hit it, come at the bed from another side
            DebugLog.event("bedwars: ${BwWorld.block(mineAt).localizedName} at $mineAt can't be broken, trying another side")
            nextSide(bed)
            return
        }
        // a covered bed and TNT in the bag: blow the defence open (much faster than digging through layers)
        if (tntStep(bed, obstacle)) return
        if (mineAt != obstaclePos) {
            obstaclePos = mineAt
            obstacleSince = now
        }
        // something that won't break (part of the map): come at the bed from another side
        val limit = if (BwWorld.block(mineAt) == net.minecraft.init.Blocks.obsidian) 12000 else 5000
        if (now - obstacleSince > limit) {
            DebugLog.event("bedwars: can't get through ${BwWorld.block(mineAt).localizedName} at $mineAt, trying another side")
            nextSide(bed)
            return
        }
        // crouched while digging into their defence: name tag hidden behind the blocks
        Movement.startSneaking()
        BwActions.mine(mineAt)
    }

    /** The nearest breakable defence block around a bed spot we can't see a bed at (it's under them). */
    private fun coverAround(spot: BlockPos): BlockPos? {
        var best: BlockPos? = null
        var bestD = Double.MAX_VALUE
        val eyes = BwWorld.eyes()
        for (dx in -3..3) for (dy in -1..3) for (dz in -3..3) {
            val b = spot.add(dx, dy, dz)
            if (!BwWorld.solid(b) || !canBreak(b)) continue
            val d = eyes.distanceTo(BwWorld.center(b)) + b.distanceSq(spot) * 0.3
            if (d < bestD) { bestD = d; best = b }
        }
        return best
    }

    /** Go round to the next side of the bed (north, east, south, west, then on top). */
    private fun nextSide(bed: BlockPos) {
        val sides = listOf(bed.north(2), bed.east(2), bed.south(2), bed.west(2), bed.up(2))
        sideIndex = (sideIndex + 1) % sides.size
        repositionTo = sides[sideIndex]
        obstaclePos = null
        Movement.clearAll()
    }

    private fun hunt() {
        val enemy = opponent()
        if (enemy == null) {
            // nobody in sight: walk over to the enemy bases one after another (that's where they are)
            if (enemyBases.isEmpty()) {
                Navigator.stop()
                return
            }
            // bases of teams with no bed but players left first (final kills), skip teams that are out
            val bedless = BwScoreboard.bedlessCodes()
            val finals = enemyBases.filter { BwScoreboard.bedTeam(it) in bedless }
            val live = enemyBases.filter { val c = BwScoreboard.bedTeam(it); c == null || BwScoreboard.teams[c]?.state != BwScoreboard.State.OUT }
            val pool = if (finals.isNotEmpty()) finals else if (live.isNotEmpty()) live else enemyBases
            // nobody where we looked: try the other bases and the diamond/emerald generators (the middle) too,
            // nearest first, never the one we just checked (stood 100 s at an empty base once, AFK-kicked)
            val now = System.currentTimeMillis()
            val gens = gemGens.keys.map { BlockPos.fromLong(it) }
            var spots = (pool + enemyBases + gens).distinct().filter { (huntVisited[it.toLong()] ?: 0L) < now }
            if (spots.isEmpty()) { huntVisited.clear(); spots = (pool + enemyBases + gens).distinct() }
            val base = if (pool.any { it in spots }) pool.filter { it in spots }.minByOrNull { Navigator.distTo(it) }!!
                else spots.minByOrNull { Navigator.distTo(it) }!!
            Navigator.goTo(base, 4.0, true)
            when (Navigator.tick()) {
                Navigator.Status.ARRIVED, Navigator.Status.STUCK -> {
                    huntVisited[base.toLong()] = now + 45000
                    DebugLog.event("bedwars: nobody at $base, looking somewhere else")
                    huntBase++
                }
                Navigator.Status.NO_BLOCKS -> go(Step.HOME)
                else -> {}
            }
            return
        }
        // close and on the same flat ground: just run at them (the fight takes over at ~6 blocks)
        val p = mc.thePlayer
        val dist = p.getDistanceToEntity(enemy)
        if (dist < 16f && enemy.onGround && abs(enemy.posY - p.posY) < 1.5 && groundBetween(enemy)) {
            Navigator.stop()
            BwAim.lookAt(Vec3(enemy.posX, enemy.posY + enemy.eyeHeight * 0.9, enemy.posZ), 20f)
            Movement.stopSneaking()
            Movement.startSprinting()
            Movement.startForward()
            return
        }
        Navigator.goTo(BlockPos(enemy.posX, enemy.posY, enemy.posZ), 3.0, true)
        if (Navigator.tick() == Navigator.Status.NO_BLOCKS) go(Step.HOME)
    }

    private val huntVisited = HashMap<Long, Long>()
    private var chasing = false
    private var guardHoldUntil = 0L
    private var guarding = false

    /** Coming toward our base (their movement points at it). */
    private fun approachingBase(e: EntityPlayer, home: BlockPos): Boolean {
        val vx = e.posX - e.prevPosX
        val vz = e.posZ - e.prevPosZ
        val tx = home.x + 0.5 - e.posX
        val tz = home.z + 0.5 - e.posZ
        val len = Math.sqrt(tx * tx + tz * tz).coerceAtLeast(0.01)
        // bridging is slow: any movement our way counts; standing still on the bridge counts too
        return (vx * tx + vz * tz) / len > -0.01
    }

    /**
     * Stand at the edge of our island nearest to them (where their bridge will arrive), facing them, and let
     * the fight start when they're in reach. Knocking someone off their own bridge is the easiest kill there is.
     */
    private fun guard(e: EntityPlayer, home: BlockPos) {
        val p = mc.thePlayer
        var best: BlockPos? = null
        var bestD = Double.MAX_VALUE
        for (dx in -14..14) for (dz in -14..14) for (dy in -2..2) {
            val c = home.add(dx, dy, dz)
            if (!BwWorld.standOn(c.down()) || BwWorld.solid(c) || BwWorld.solid(c.up())) continue
            // part of the island (a few blocks of ground around), not someone else's bridge
            var ground = 0
            for (ax in -1..1) for (az in -1..1) if (BwWorld.solid(c.down().add(ax, 0, az))) ground++
            if (ground < 6) continue
            val d = e.getDistanceSq(c.x + 0.5, c.y.toDouble(), c.z + 0.5)
            if (d < bestD) { bestD = d; best = c }
        }
        val spot = best ?: return
        Navigator.goTo(spot, 0.8, false)
        if (Navigator.tick() == Navigator.Status.ARRIVED) {
            Movement.clearAll()
            BwAim.lookAt(Vec3(e.posX, e.posY + e.eyeHeight * 0.9, e.posZ), 12f)
        }
    }
    private var chaseStart = 0L

    /** Run at them on open ground, or path (bridging if needed) to them. The fight takes over at ~6 blocks. */
    private fun chase(enemy: EntityPlayer) {
        val p = mc.thePlayer
        if (groundBetween(enemy) && abs(enemy.posY - p.posY) < 2.5) {
            Navigator.stop()
            BwAim.lookAt(Vec3(enemy.posX, enemy.posY + enemy.eyeHeight * 0.9, enemy.posZ), 20f)
            Movement.stopSneaking()
            Movement.startSprinting()
            Movement.startForward()
            // sprint-jump to close a longer distance faster
            if (p.onGround && p.getDistanceToEntity(enemy) > 7f) Movement.singleJump(RandomUtils.randomIntInRange(60, 110))
            return
        }
        Navigator.goTo(BlockPos(enemy.posX, enemy.posY, enemy.posZ), 2.5, true)
        Navigator.tick()
    }

    // ------------------------------------------------------------------ towering up

    private var towering = false
    private var lastTowerAt = 0L
    private var towerTo = 0
    private var towerStartY = 0.0
    private var heightTarget: EntityPlayer? = null
    private var heightUntil = 0L

    /**
     * We're above them (towered up, or just higher ground): don't wander off down some other route. Bridge
     * straight over to above them at our height, then come down on top of them and hit them off (the fight takes
     * it from there). Done once we're on them, they're gone, or it's taking too long.
     */
    private fun heightPlay(): Boolean {
        val e = heightTarget ?: return false
        val p = mc.thePlayer
        val now = System.currentTimeMillis()
        if (now > heightUntil || e.isDead || e.health <= 0f || p.posY < e.posY + 0.8 || BwWorld.blockCount() < 4) {
            heightTarget = null
            Navigator.stop()
            return false
        }
        val hx = e.posX - p.posX
        val hz = e.posZ - p.posZ
        if (hx * hx + hz * hz > 14.0 * 14.0) {
            heightTarget = null // they ran off: not worth chasing at this height, back to the bed
            Navigator.stop()
            DebugLog.event("bedwars: ${e.name} got away, back to the plan")
            return false
        }
        if (hx * hx + hz * hz < 3.0 * 3.0) {
            heightTarget = null // right above them: the fight takes over (drop on them, hit them off)
            Navigator.stop()
            return false
        }
        // a spot just short of them, at our height
        val len = Math.sqrt(hx * hx + hz * hz)
        val tx = e.posX - hx / len * 1.5
        val tz = e.posZ - hz / len * 1.5
        Navigator.noBigDropsUntil = now + 3000
        Navigator.goTo(BlockPos(tx, BwWorld.feet().y.toDouble(), tz), 1.0, true)
        Navigator.tick()
        return true
    }

    /**
     * Bridging toward someone who's standing at the end waiting to hit us off: build straight up a few blocks
     * first, then carry on bridging from up there (we come in above them, they can't knock us off as easily).
     */
    private fun towerAbove(): Boolean {
        val p = mc.thePlayer
        val e = opponent()
        if (towering) {
            // knocked off / fell while building: stop (towering in mid-air is how it died last time)
            if (!p.onGround && p.posY < towerStartY - 1.5) {
                towering = false
                Movement.clearAll()
                DebugLog.event("bedwars: fell while building up, stopped")
                return false
            }
            if (e == null || BwWorld.feet().y >= towerTo || BwWorld.blockCount() < 8 || System.currentTimeMillis() - lastTowerAt > 8000) {
                towering = false
                Movement.clearAll()
                Navigator.replan()
                Navigator.noBigDropsUntil = System.currentTimeMillis() + 20000
                DebugLog.event("bedwars: towered up to y=${BwWorld.feet().y}, going over to them from up here")
                if (e != null) { heightTarget = e; heightUntil = System.currentTimeMillis() + 10000 }
                return false
            }
            BwActions.pillarUp()
            return true
        }
        if (e == null || !Navigator.isBridging() || !e.onGround || !p.onGround || clutching || BwWorld.blockCount() < 24) return false
        if (!BwWorld.solid(BwWorld.feet().down())) return false
        val dx = e.posX - p.posX
        val dz = e.posZ - p.posZ
        val flat = Math.sqrt(dx * dx + dz * dz)
        if (flat > 14 || flat < 4) return false
        // they're ahead of us (toward where we're going) and not already below us by a lot
        val bed = targetBed ?: return false
        val tx = bed.x + 0.5 - p.posX
        val tz = bed.z + 0.5 - p.posZ
        if (dx * tx + dz * tz <= 0) return false
        if (p.posY > e.posY + 2.5) return false
        // once per approach (not up and up while they pillar too)
        if (System.currentTimeMillis() - lastTowerAt < 25000) return false
        lastTowerAt = System.currentTimeMillis()
        towering = true
        towerStartY = p.posY
        towerTo = (e.posY + 3).toInt().coerceAtMost(BwWorld.feet().y + 5)
        Navigator.stop()
        DebugLog.event("bedwars: ${e.name} is waiting ahead, building up to y=$towerTo")
        return true
    }

    /** Solid ground all along the straight line to them, and nothing in the way (safe to just run). */
    private fun groundBetween(e: EntityPlayer): Boolean {
        val p = mc.thePlayer
        val dx = e.posX - p.posX
        val dz = e.posZ - p.posZ
        val n = (Math.sqrt(dx * dx + dz * dz) * 2).toInt().coerceAtLeast(1)
        for (i in 1..n) {
            val x = p.posX + dx * i / n
            val z = p.posZ + dz * i / n
            val b = BlockPos(x, p.posY - 0.5, z)
            if (!BwWorld.solid(b)) return false
            if (BwWorld.solid(b.up()) || BwWorld.solid(b.up(2))) return false
        }
        return true
    }

    /** Back to our generator (over our own bridge) to collect and buy more. */
    private fun home() {
        val g = generator ?: spawn ?: return
        Navigator.goTo(g, 1.0, BwWorld.blockCount() > 0)
        if (Navigator.tick() == Navigator.Status.ARRIVED) {
            collectUntilIron = DuckDueller.config?.bedwarsRespawnIron ?: 12
            go(Step.COLLECT)
        }
    }

    // ------------------------------------------------------------------ fighting

    private var eatingUntil = 0L
    private var lastEat = 0L
    private var defending = false
    private var standoffSince = 0L
    private var fightPauseUntil = 0L
    private var knockLogged = false
    private var lastBedCheck = 0L

    /** An enemy at (or heading for) our bed: the closest one to it within 18 blocks, if it's still standing. */
    private fun bedRaider(): EntityPlayer? {
        if (ownBedGone) return null
        val bed = ownBed ?: return null
        val me = mc.thePlayer
        var best: EntityPlayer? = null
        var bestD = 32.0 * 32.0
        val defenceBroken = System.currentTimeMillis() - defenceHitAt < 8000
        for (e in mc.theWorld.playerEntities) {
            if (e === me || e.isInvisible || e.isDead || e.health <= 0f || e.isSpectator) continue
            if (me.isOnSameTeam(e) || sameArmorColor(me, e)) continue
            if (e.name.contains("§") || mc.netHandler?.getPlayerInfo(e.uniqueID) == null) continue
            if (armorColor(e) == null) continue
            if ((unreachable[e.name] ?: 0L) > System.currentTimeMillis()) continue // behind a wall: can't get at them
            val d = e.getDistanceSq(bed)
            if (abs(e.posY - bed.y) > 8) continue
            // near it (24), or further out (32) while the defence is being broken or they're coming at it
            val coming = approachingBase(e, bed)
            // already defending: keep at it until they're clearly away (no "at risk / safe" flip-flop)
            val limit = if (defenceBroken || defending) 30.0 * 30.0 else if (coming) 26.0 * 26.0 else 20.0 * 20.0
            if (d < limit && d < bestD) { bestD = d; best = e }
        }
        return best
    }

    /** Is our bed still there? (chat says so too, but a block check catches it if we missed the message) */
    private fun checkOwnBed() {
        val bed = ownBed ?: return
        val now = System.currentTimeMillis()
        if (ownBedGone || now - lastBedCheck < 1000) return
        lastBedCheck = now
        if (mc.theWorld.isBlockLoaded(bed) && !BwWorld.isBed(bed)) {
            ownBedGone = true; if (ownBedGoneAt == 0L) ownBedGoneAt = System.currentTimeMillis()
            DebugLog.event("bedwars: our bed is gone (no bed at $bed): playing safe from now on")
            ChatUtils.info("Bed Wars: our bed is gone - no respawns, playing safe")
        }
    }

    /** HP under which we eat before / in a fight: higher once there are no respawns. */
    private fun eatAt(): Float = if (ownBedGone) 14f else 12f
    /** Only this low (and well behind them) do we break off a fight to go and heal. */
    private val RETREAT_HP = 7f

    /**
     * Hurt and an enemy is coming (but not hitting us yet): eat a golden apple now so the fight starts at
     * full health. Steps back from them while eating if there's ground behind.
     */
    private var mobLogged: net.minecraft.entity.Entity? = null

    /**
     * The nearest enemy base mob within 5 blocks: an iron golem (Dream Defender) or silverfish (Bedbug) that isn't
     * ours. Ours: its name tag is in our team colour, or (no colour to go by) it's by our own bed and hasn't hit us.
     */
    private fun hostileMob(): net.minecraft.entity.EntityLivingBase? {
        val p = mc.thePlayer
        val ours = BwScoreboard.ourCode()
        var best: net.minecraft.entity.EntityLivingBase? = null
        var bestD = 5.0 * 5.0
        for (e in mc.theWorld.loadedEntityList) {
            if (e !is net.minecraft.entity.monster.EntityIronGolem && e !is net.minecraft.entity.monster.EntitySilverfish) continue
            val m = e as net.minecraft.entity.EntityLivingBase
            if (m.isDead || m.health <= 0f) continue
            val d = p.getDistanceSqToEntity(m)
            if (d > bestD || abs(m.posY - p.posY) > 3) continue
            val code = if (m.hasCustomName()) BwScoreboard.nameCode(m.customNameTag) else null
            val home = ownBed
            val friendly = when {
                code != null && ours != null -> code == ours
                else -> home != null && m.getDistanceSq(home) < 25.0 * 25.0 && p.hurtTime == 0
            }
            if (friendly) continue
            bestD = d
            best = m
        }
        return best
    }

    private fun fightMob(m: net.minecraft.entity.EntityLivingBase) {
        val p = mc.thePlayer
        if (mobLogged !== m) {
            mobLogged = m
            if (fighting) stopFight()
            Navigator.stop()
            DebugLog.event("bedwars: fighting a ${if (m is net.minecraft.entity.monster.EntityIronGolem) "Dream Defender (iron golem)" else "Bedbug (silverfish)"} ${"%.1f".format(p.getDistanceToEntity(m))} blocks away")
        }
        if (!BwWorld.hold("sword")) BwWorld.hold("pickaxe")
        BwAim.lookAt(Vec3(m.posX, m.posY + m.height * 0.6, m.posZ), 25f)
        Movement.stopSneaking()
        Movement.clearLeftRight()
        val d = p.getDistanceToEntity(m)
        // golems hit hard and throw you up: hit and keep a little room (never toward the void)
        if (d > 2.6f && groundToward(0f)) { Movement.startForward(); Movement.startSprinting() }
        else Movement.stopForward()
        if (d < 1.6f && groundToward(180f)) Movement.startBackward() else Movement.stopBackward()
        if (d <= 3.2f) Mouse.startLeftAC() else Mouse.stopLeftAC()
    }

    private var retreating = false
    private var retreatStart = 0L

    private fun preHeal(): Boolean {
        val p = mc.thePlayer
        val now = System.currentTimeMillis()
        if (now < eatingUntil) {
            // falling with nothing under us: stop eating, the clutch needs the hands
            var below = false
            for (k in 1..8) if (BwWorld.solid(BwWorld.feet().down(k))) { below = true; break }
            if (!p.onGround && !below) {
                eatingUntil = 0L
                Mouse.rClickUp()
                BwWorld.holdBlocks()
                DebugLog.event("bedwars: falling, stopped eating to clutch")
                return false
            }
            // they caught up: stop eating, fight (eating in their face just loses the fight)
            val ce = opponent()
            if (ce != null && p.getDistanceToEntity(ce) < 4f) {
                eatingUntil = 0L
                Mouse.rClickUp()
                if (!BwWorld.hold("sword")) BwWorld.hold("pickaxe")
                lastEat = now - 2000
                DebugLog.event("bedwars: ${ce.name} caught up while eating, fighting instead")
                return false
            }
            // keep getting away while we eat (slower, but every block of distance helps)
            runFrom(ce)
            return true
        }
        if (eatingUntil != 0L) { eatingUntil = 0L; Movement.stopForward() }
        if (step == Step.SHOPPING || step == Step.SORT || step == Step.FIND_GEN || Navigator.isBridging()) { retreating = false; return false }
        if (step == Step.BREAK_BED && commitToBed()) { retreating = false; return false } // the bed comes first
        if (retreating) {
            val e = opponent()
            val d = if (e != null) p.getDistanceToEntity(e) else 99f
            // far enough: eat now (7.5 blocks, or 5 if they've stopped coming) - on the ground only (flying off a
            // knockback isn't "got away")
            if (p.onGround && (e == null || d >= 9f || (d >= 6.5f && !approaching(e)))) {
                retreating = false
                startEating("got away, enemy ${"%.1f".format(d)} blocks off")
                return true
            }
            if (now - retreatStart > 3000) {
                // they keep up: no room to eat - fight (try healing again a bit later)
                retreating = false
                lastEat = now - 2000
                DebugLog.event("bedwars: couldn't get away to heal (${"%.1f".format(d)} blocks), fighting")
                return false
            }
            runFrom(e)
            return true
        }
        if (p.health > eatAt() || now - lastEat < 6000) return false
        if (p.isPotionActive(net.minecraft.potion.Potion.regeneration)) return false
        if (BwWorld.count("appleGold") == 0) return false
        val e = opponent() ?: return false
        val d = p.getDistanceToEntity(e)
        if (d > 16f) return false // nobody near: no hurry
        // winning anyway (they're as low or lower, or nearly dead): no need to heal, finish them
        if (e.health <= p.health || e.health <= 8f) return false
        if (d >= 9f) {
            if (!p.onGround) return false
            startEating("an enemy ${"%.1f".format(d)} blocks away")
            return true
        }
        // right on us (in sword range): running just hands them free hits on our back (that's how most
        // "ran off to heal" deaths went) - fight on; we eat once a knockback trade gives us a gap
        if (d < 3.5f) return false
        // running off costs the fight (they chase and hit our back): only when it's clearly lost otherwise -
        // low AND well behind them. Anything closer than that: fight it out
        if (p.health > RETREAT_HP || e.health < p.health + 6f) return false
        // too close to eat: run off first, eat once there's room
        retreating = true
        retreatStart = now
        if (fighting) stopFight()
        Navigator.stop()
        DebugLog.event("bedwars: ${"%.1f".format(p.health)} hp, running off from ${e.name} (${"%.1f".format(d)} blocks) to heal")
        runFrom(e)
        return true
    }

    /**
     * Run away from them: straight away if there's ground that way, else the nearest direction that has ground
     * (never into the void). Sprint and jump when not eating.
     */
    private fun runFrom(e: EntityPlayer?) {
        val p = mc.thePlayer
        Mouse.stopLeftAC()
        Movement.stopBackward()
        Movement.clearLeftRight()
        Movement.stopSneaking()
        if (e == null) { Movement.stopForward(); return }
        val away = Math.toDegrees(Math.atan2(p.posZ - e.posZ, p.posX - e.posX)).toFloat() - 90f
        var yaw: Float? = null
        for (off in listOf(0f, 30f, -30f, 60f, -60f, 90f, -90f)) {
            if (groundAlong(away + off)) { yaw = away + off; break }
        }
        if (yaw == null) { Movement.stopForward(); Movement.stopSprinting(); return }
        BwAim.turnTo(yaw, BwHuman.walkPitch(), 25f)
        val err = abs(net.minecraft.util.MathHelper.wrapAngleTo180_float(yaw - p.rotationYaw))
        if (err < 50f && groundToward(0f)) {
            Movement.startForward()
            if (System.currentTimeMillis() >= eatingUntil) {
                Movement.startSprinting()
                if (p.onGround && err < 20f && RandomUtils.randomIntInRange(0, 99) < 30) Movement.singleJump(RandomUtils.randomIntInRange(70, 110))
            }
        } else Movement.stopForward()
    }

    /** Ground (a drop of 2 at most) at 1, 2 and 3 blocks along this yaw: safe to run that way. */
    private fun groundAlong(yawDeg: Float): Boolean {
        val p = mc.thePlayer
        val r = Math.toRadians(yawDeg.toDouble())
        for (d in listOf(1.0, 2.0, 3.0)) {
            val b = BlockPos(p.posX - Math.sin(r) * d, p.posY - 0.5, p.posZ + Math.cos(r) * d)
            if (!BwWorld.solid(b) && !BwWorld.solid(b.down()) && !BwWorld.solid(b.down(2))) return false
            if (BwWorld.solid(b.up()) && BwWorld.solid(b.up(2))) return false
        }
        return true
    }

    // ---------- bed or fight?
    private var commitLogged = 0L

    /**
     * At their bed with an enemy close: keep breaking it, or turn and fight? Break when it's (nearly) open
     * (little defence left between us and it) and we can take a few hits; fight when the defence is thick or
     * we're about to die.
     */
    private fun commitToBed(): Boolean {
        val bed = targetBed ?: return false
        if (!BwWorld.isBed(bed)) return false
        val p = mc.thePlayer
        if (p.getDistanceSq(bed) > 5.0 * 5.0) return false
        // how much is still in the way: the blocks on the line from our eyes to the bed, by hardness
        val eyes = BwWorld.eyes()
        val c = BwWorld.center(bed)
        val seen = HashSet<BlockPos>()
        var hard = 0.0
        val n = 25
        for (i in 1 until n) {
            val b = BlockPos(eyes.xCoord + (c.xCoord - eyes.xCoord) * i / n, eyes.yCoord + (c.yCoord - eyes.yCoord) * i / n, eyes.zCoord + (c.zCoord - eyes.zCoord) * i / n)
            if (BwWorld.isBed(b) || !BwWorld.solid(b) || !seen.add(b)) continue
            hard += mc.theWorld.getBlockState(b).block.getBlockHardness(mc.theWorld, b).toDouble().coerceAtLeast(0.5)
        }
        val e = opponent()
        val ed = if (e != null) p.getDistanceToEntity(e) else 99f
        val hp = p.health
        val commit = when {
            hard == 0.0 -> !(ed < 2.5f && hp < 6f)           // it's open: one hit and it's gone
            hard <= 3.5 -> ed > 3.0f && hp >= 8f              // a layer or so of wool / wood left
            else -> ed > 8f                                   // thick defence: only with nobody close
        }
        val now = System.currentTimeMillis()
        if (e != null && ed < 8f && now - commitLogged > 3000) {
            commitLogged = now
            DebugLog.event("bedwars: ${if (commit) "staying on the bed" else "turning to fight"} (defence ${"%.1f".format(hard)} hardness, ${e.name} ${"%.1f".format(ed)} away, ${"%.0f".format(hp)} hp)")
        }
        return commit
    }

    private fun startEating(why: String) {
        val now = System.currentTimeMillis()
        if (!BwWorld.hold("appleGold")) return
        lastEat = now
        val t = RandomUtils.randomIntInRange(1700, 1900)
        eatingUntil = now + t + 150
        Mouse.stopLeftAC()
        Movement.stopForward()
        Mouse.rClick(t)
        DebugLog.event("bedwars: eating a golden apple at ${"%.1f".format(mc.thePlayer.health)} hp ($why)")
    }

    /**
     * Where around them is the void (a drop with nothing under it)? The direction from them to it, or null.
     * Knock them that way and they're gone.
     */
    private fun voidBeside(e: EntityPlayer): Vec3? {
        var bx = 0.0
        var bz = 0.0
        var n = 0
        for (i in 0 until 8) {
            val a = Math.PI * 2 * i / 8
            val dx = Math.cos(a)
            val dz = Math.sin(a)
            for (r in listOf(1.5, 2.5)) {
                val b = BlockPos(e.posX + dx * r, e.posY - 0.5, e.posZ + dz * r)
                var ground = false
                for (k in 0..6) if (BwWorld.solid(b.down(k))) { ground = true; break }
                if (!ground) { bx += dx; bz += dz; n++; break }
            }
        }
        if (n == 0 || n >= 7) return null
        val len = Math.sqrt(bx * bx + bz * bz)
        if (len < 0.3) return null
        return Vec3(bx / len, 0.0, bz / len)
    }

    private var climbLogged = false
    private var sumoMode = false
    private var wallSince = 0L
    private var wallLogged: BlockPos? = null
    private var stallKey = ""
    private var fightTarget = ""
    private var stallSince = 0L
    /** Players we can't get at right now (behind a wall): no fights with them until then. */
    private val unreachable = HashMap<String, Long>()
    // the "sumo style by the void" and "let them come to us" fight styles: off (the fights went worse with them)
    private val SUMO_FIGHTS = false
    private val PATIENT_FIGHTS = false
    private var patientUntil = 0L
    private var patientFor: String? = null
    private var patientLogged: String? = null

    /**
     * Not every fight needs charging in: about half the time (and always when they're jumping in at us), stand
     * our ground on solid footing, face them, a little side to side, sprint ready - they walk into our reach and
     * eat the first hit. Not on a bridge / by the void (there we fight sumo style), not when they're at our bed.
     */
    private var patientStrafing = false

    private fun letThemCome(e: EntityPlayer, dist: Float): Boolean {
        val r = letThemCome0(e, dist)
        if (!r && patientStrafing) { patientStrafing = false; Combat.stopRandomStrafe() }
        return r
    }

    private fun letThemCome0(e: EntityPlayer, dist: Float): Boolean {
        val me = mc.thePlayer
        val now = System.currentTimeMillis()
        if (patientFor != e.name) {
            patientFor = e.name
            // decide once per enemy for a while
            patientUntil = if (RandomUtils.randomIntInRange(0, 99) < 50) now + 15000 else 0L
        }
        val jumpingIn = !e.onGround && approaching(e)
        if (now > patientUntil && !jumpingIn) return false
        if (!me.onGround || dist > 12f || !approaching(e)) return false
        val solid = !(WorldUtils.airInBack(me, 2f) || WorldUtils.airOnLeft(me, 2f) || WorldUtils.airOnRight(me, 2f) || WorldUtils.airInFront(me, 2f))
        if (!solid || onBridge(me)) return false
        if (patientLogged != e.name) { patientLogged = e.name; DebugLog.event("bedwars: letting ${e.name} come to us (${"%.1f".format(dist)} blocks)") }
        Navigator.stop()
        Mouse.startTracking()
        if (!BwWorld.hold("sword")) BwWorld.hold("pickaxe")
        Movement.stopForward(); Movement.stopBackward(); Movement.stopSneaking()
        Movement.startSprinting()
        Combat.startRandomStrafe(500, 900)
        patientStrafing = true
        if (dist <= 3.6f) Mouse.startLeftAC() else Mouse.stopLeftAC()
        return true
    }

    /** The Sumo bot's movement (its edge play), for fights next to the void. */
    private fun sumoMove(dist: Float) {
        val me = mc.thePlayer
        Movement.stopBackward()
        if (!me.isSprinting) Movement.startSprinting()
        val clear = dist <= 3f || combo >= 2
        if (!clear && !tapping) {
            // strafe toward the side with more ground under it
            val le = WorldUtils.distanceToLeftEdge(me)
            val re = WorldUtils.distanceToRightEdge(me)
            if (abs(le - re) > 1) {
                Combat.stopRandomStrafe()
                if (le < re) { Movement.stopLeft(); Movement.startRight() } else { Movement.stopRight(); Movement.startLeft() }
            } else Combat.startRandomStrafe(900, 1400)
        }
        if (clear) { Combat.stopRandomStrafe(); Movement.clearLeftRight() }
        if (dist < 1.2f) Movement.stopForward() else if (!tapping) Movement.startForward()
        // jump only with plenty of ground around (a combo going, them a bit away)
        if (combo >= 3 && dist >= 3.2f && me.onGround && !(WorldUtils.airInBack(me, 5f) || WorldUtils.airOnLeft(me, 5f) ||
                WorldUtils.airOnRight(me, 5f)) && !WorldUtils.airInFront(me, 3f)) Movement.singleJump(RandomUtils.randomIntInRange(100, 150))
        // don't walk off the front
        if (WorldUtils.airInFront(me, 2f) && me.onGround) Movement.startSneaking() else Movement.stopSneaking()
        // void behind us: push forward (into them), no strafing
        if (WorldUtils.airInBack(me, 2.5f) && me.onGround) {
            Combat.stopRandomStrafe()
            Movement.startForward()
            Movement.clearLeftRight()
        }
    }

    private fun fight(dist: Float) {
        val now = System.currentTimeMillis()
        if (now < eatingUntil) return // eating: hold still-ish, don't swap items
        // low: eat a golden apple (not in the middle of a combo, and not too often)
        val hp = mc.thePlayer.health
        // eat only with a little room (eating in their face just loses the trade), or when it's that or die
        val eatRoom = true // too close to eat: we run off first (preHeal)
        val foe = opponent()
        val winning = foe != null && (foe.health <= hp || foe.health <= 8f)
        if (hp <= eatAt() - 2f && eatRoom && !winning && dist >= 3.5f && now - lastEat > 6000 && combo == 0 && BwWorld.count("appleGold") > 0 &&
            !mc.thePlayer.isPotionActive(net.minecraft.potion.Potion.regeneration)) {
            if (dist >= 9f && mc.thePlayer.onGround) startEating("in the fight")
            else if (hp <= RETREAT_HP && foe != null && foe.health >= hp + 6f) {
                retreating = true
                retreatStart = now
                stopFight()
                Navigator.stop()
                DebugLog.event("bedwars: ${"%.1f".format(hp)} hp, running off to heal")
            }
            return
        }
        // a block between us and them (our swings hit it, not them): dig through it if it's a placed block,
        // otherwise give this one up for a bit and go round - no swinging at a wall for a minute
        val tgt = opponent()
        val mo0 = mc.objectMouseOver
        if (tgt != null && dist <= 3.6f && mo0 != null && mo0.typeOfHit == net.minecraft.util.MovingObjectPosition.MovingObjectType.BLOCK) {
            if (wallSince == 0L) wallSince = now
            if (now - wallSince > 1200) {
                val wb = mo0.blockPos
                if (canBreak(wb) && !BwActions.floorWithDropBelow(wb)) {
                    if (wallLogged != wb) { wallLogged = wb; DebugLog.event("bedwars: ${BwWorld.block(wb).localizedName} between us and ${tgt.name}, digging through") }
                    Mouse.stopLeftAC()
                    BwActions.mine(wb)
                    return
                }
                // at our bed: never leave them be - break into their box from any side we can reach
                val home0 = ownBed
                if (home0 != null && tgt.getDistanceSq(home0) < 8.0 * 8.0) {
                    val tp = BlockPos(tgt.posX, tgt.posY, tgt.posZ)
                    var box: BlockPos? = null
                    var bd = Double.MAX_VALUE
                    for (dx in -1..1) for (dy in 0..2) for (dz in -1..1) {
                        val b = tp.add(dx, dy, dz)
                        if (!BwWorld.solid(b) || !canBreak(b)) continue
                        val d = BwWorld.eyes().distanceTo(BwWorld.center(b))
                        if (d < 4.5 && d < bd) { bd = d; box = b }
                    }
                    if (box != null) {
                        if (wallLogged != box) { wallLogged = box; DebugLog.event("bedwars: ${tgt.name} boxed in at our bed, breaking in at $box") }
                        Mouse.stopLeftAC()
                        BwActions.mine(box)
                        return
                    }
                }
                DebugLog.event("bedwars: can't reach ${tgt.name} (a block in the way), leaving them for now")
                unreachable[tgt.name] = now + 10000
                wallSince = 0L
                stopFight()
                return
            }
        } else wallSince = 0L
        // nobody's hurt anybody for a long while: this fight isn't happening, move on
        if (tgt != null) {
            val key = "${"%.0f".format(mc.thePlayer.health)}/${"%.0f".format(tgt.health)}"
            if (key != stallKey) { stallKey = key; stallSince = now }
            else if (now - stallSince > 12000 && combo == 0) {
                DebugLog.event("bedwars: no hits either way for 12 s against ${tgt.name}, moving on")
                unreachable[tgt.name] = now + 10000
                stallSince = now
                stopFight()
                return
            }
        }
        if (!BwWorld.hold("sword")) BwWorld.hold("pickaxe")
        Movement.stopSneaking() // no crouching in a fight (that was left on from digging at their bed)
        Mouse.startTracking()
        // click only when they're about in reach (swinging at someone 5 blocks away just looks silly)
        if (dist <= 3.6f) Mouse.startLeftAC() else Mouse.stopLeftAC()
        val enemy0 = opponent()
        // they're up on a pillar / ledge right above us: can't hit them from down here, build up to them
        if (enemy0 != null) {
            val me = mc.thePlayer
            val up = enemy0.posY - me.posY
            val hx = enemy0.posX - me.posX
            val hz = enemy0.posZ - me.posZ
            if (up >= 1.8 && hx * hx + hz * hz <= 9.0 && BwWorld.blockCount() > 4 && (me.onGround || me.motionY > 0)) {
                Mouse.stopLeftAC()
                if (!climbLogged) { climbLogged = true; DebugLog.event("bedwars: ${enemy0.name} is ${"%.1f".format(up)} above us, building up to them") }
                BwActions.pillarUp()
                return
            }
        }
        climbLogged = false
        // they're coming in (walking or jumping at us): wait for them on our spot and get the first hit as they
        // land in reach, rather than running into their sword
        if (PATIENT_FIGHTS && enemy0 != null && dist > 3.6f && approaching(enemy0) && letThemCome(enemy0, dist)) return

        // near the void (us or them) and not on a 1-wide bridge: fight like the Sumo bot - keep away from our
        // edges, never back toward the void, sneak at an edge ahead, w-tap, push them toward theirs
        if (SUMO_FIGHTS && enemy0 != null && !onBridge(enemy0) && mc.thePlayer.onGround) {
            val me = mc.thePlayer
            val meEdgy = WorldUtils.airInBack(me, 3f) || WorldUtils.airOnLeft(me, 3f) || WorldUtils.airOnRight(me, 3f) || WorldUtils.airInFront(me, 2f)
            val themEdgy = WorldUtils.airInBack(enemy0, 3f) || WorldUtils.airOnLeft(enemy0, 3f) || WorldUtils.airOnRight(enemy0, 3f)
            if (meEdgy || themEdgy) {
                if (!sumoMode) { sumoMode = true; DebugLog.event("bedwars: fighting ${enemy0.name} by the void, sumo style") }
                sumoMove(dist)
                return
            }
        }
        if (sumoMode) { sumoMode = false; Combat.stopRandomStrafe() }
        if (enemy0 != null && onBridge(enemy0)) {
            bridgeFight(enemy0, dist)
            return
        }
        // no crouching (it's slow and gives up the fight): sprint, and just never step or strafe into a drop
        Movement.stopSneaking()
        Movement.startSprinting()
        val p0 = mc.thePlayer
        val safeAhead = groundToward(0f)
        val voidBehind = !groundToward(180f)
        if (!tapping) {
            // the void behind us: never give ground, keep pushing into them
            if ((dist > MeleeBrain.comboStopDist || voidBehind) && safeAhead) Movement.startForward() else Movement.stopForward()
        }
        if (p0.onGround && safeAhead) {
            // jump reset: jump the moment we're hit (takes less knockback, like players do)
            if (p0.hurtTime == 9 && RandomUtils.randomIntInRange(0, 99) < 65) Movement.singleJump(RandomUtils.randomIntInRange(80, 120))
            // closing in from range: a sprint-jump now and then
            else if (dist in 3.6f..6f && RandomUtils.randomIntInRange(0, 99) < 12) Movement.singleJump(RandomUtils.randomIntInRange(70, 110))
        }
        // the void is right behind them: get on the far side so our hits knock them into it
        val enemy = opponent()
        // only once they're in reach: working round from further away just stops us closing in
        val vd = if (enemy != null && dist <= 3.4f) voidBeside(enemy) else null
        if (enemy != null && vd != null) {
            val p = mc.thePlayer
            val wantX = enemy.posX - vd.xCoord * 2.6 - p.posX
            val wantZ = enemy.posZ - vd.zCoord * 2.6 - p.posZ
            val yawR = Math.toRadians(p.rotationYaw.toDouble())
            // sideways part of where we want to be (relative to facing them)
            val side = wantX * Math.cos(yawR) + wantZ * Math.sin(yawR)
            if (Math.abs(side) > 0.4) {
                if (side > 0 && groundToward(-90f)) { Movement.stopRight(); Movement.startLeft() }
                else if (side < 0 && groundToward(90f)) { Movement.stopLeft(); Movement.startRight() }
                else Movement.clearLeftRight()
            } else Movement.clearLeftRight()
            if (!knockLogged) {
                knockLogged = true
                DebugLog.event("bedwars: ${enemy.name} has the void behind them, working round to knock them off")
            }
            return
        }
        knockLogged = false
        // strafe like a player (committed, late reactions, the odd fake), only to a side that has ground
        if (enemy != null) {
            when (MeleeBrain.strafe(mc.thePlayer, MeleeBrain.awayFromTheirAim(mc.thePlayer, enemy), true)) {
                -1 -> if (groundToward(-90f)) { Movement.stopRight(); Movement.startLeft() } else Movement.clearLeftRight()
                1 -> if (groundToward(90f)) { Movement.stopLeft(); Movement.startRight() } else Movement.clearLeftRight()
                else -> Movement.clearLeftRight()
            }
        } else {
            Movement.clearLeftRight()
        }
    }

    /**
     * On a narrow bridge (no ground beside us across the line to them) the fight is different: there's no room
     * to strafe and any sideways step is a fall.
     */
    private fun onBridge(e: EntityPlayer): Boolean {
        val p = mc.thePlayer
        val f = BwWorld.feet()
        if (!BwWorld.solid(f.down())) return false
        val alongX = Math.abs(e.posX - p.posX) >= Math.abs(e.posZ - p.posZ)
        val sideA = if (alongX) f.down().north() else f.down().east()
        val sideB = if (alongX) f.down().south() else f.down().west()
        return !BwWorld.solid(sideA) && !BwWorld.solid(sideB)
    }

    /**
     * Bridge fighting: face along the bridge, no strafing, stay on its centre line. Sprint and w-tap to hit
     * them back off it (that's how bridge fights are won), but don't charge so far that we run off the end.
     * If our side behind us is a drop, stand our ground instead of backing off. Knocked off: clutch (block
     * under our feet), handled every tick in [clutch].
     */
    private fun bridgeFight(e: EntityPlayer, dist: Float) {
        val p = mc.thePlayer
        val f = BwWorld.feet()
        Movement.stopSneaking()
        val alongX = Math.abs(e.posX - p.posX) >= Math.abs(e.posZ - p.posZ)
        // stay on the middle of the bridge (they knock us sideways, we step back onto the line)
        val side = if (alongX) p.posZ - (f.z + 0.5) else p.posX - (f.x + 0.5)
        if (Math.abs(side) > 0.15) {
            strafeTo(if (alongX) 0.0 else -side, if (alongX) -side else 0.0)
        } else Movement.clearLeftRight()
        // where is ground: in front (toward them) and behind?
        val toward = if (alongX) (if (e.posX > p.posX) EnumFacing.EAST else EnumFacing.WEST)
                     else (if (e.posZ > p.posZ) EnumFacing.SOUTH else EnumFacing.NORTH)
        val groundAhead = BwWorld.solid(f.down().offset(toward))
        if (p.onGround && p.hurtTime == 9 && RandomUtils.randomIntInRange(0, 99) < 60) Movement.singleJump(RandomUtils.randomIntInRange(80, 120)) // jump reset
        if (!groundAhead) {
            // the bridge ends in front of us: hold the tip and hit them as they land (in the air they fly far)
            Movement.stopForward()
            if (dist <= 3.4f) Mouse.startLeftAC()
            return
        }
        Movement.startSprinting()
        if (!tapping) {
            if (dist > MeleeBrain.comboStopDist) Movement.startForward() else Movement.stopForward()
        }
    }

    /**
     * Is there ground a step away in this direction (degrees from where we face: 0 ahead, -90 left, 90 right)?
     * A drop of 1-2 blocks is fine; only the void / a big fall counts as no ground.
     */
    private fun groundToward(offsetDeg: Float): Boolean {
        val p = mc.thePlayer
        val yaw = Math.toRadians((p.rotationYaw + offsetDeg).toDouble())
        val x = p.posX - Math.sin(yaw) * 0.9
        val z = p.posZ + Math.cos(yaw) * 0.9
        val b = BlockPos(x, p.posY - 0.5, z)
        return BwWorld.solid(b) || BwWorld.solid(b.down()) || BwWorld.solid(b.down(2))
    }

    /** Press A or D to move toward a world-space direction (sideways relative to where we face). */
    private fun strafeTo(wantX: Double, wantZ: Double) {
        val yawR = Math.toRadians(mc.thePlayer.rotationYaw.toDouble())
        if (wantX * Math.cos(yawR) + wantZ * Math.sin(yawR) > 0) { Movement.stopRight(); Movement.startLeft() }
        else { Movement.stopLeft(); Movement.startRight() }
    }

    private var lastGround: BlockPos? = null
    private var lastGroundTick = 0
    private var clutching = false

    /**
     * Knocked (or slipped) off a bridge: put a block under our feet before we drop away, like a player
     * clutching. Works against the block we were just standing on while it's still in reach.
     */
    private fun clutch(): Boolean {
        if (System.currentTimeMillis() < voidingUntil) return false // going into the void on purpose
        val p = mc.thePlayer
        val f = BwWorld.feet()
        if (p.onGround && BwWorld.solid(f.down())) {
            lastGround = f.down()
            lastGroundTick = p.ticksExisted
            if (clutching) {
                clutching = false
                DebugLog.event("bedwars: clutched")
            }
            return false
        }
        // only a real fall: going down, nothing to land on for a long way, just left solid ground
        if (p.onGround || p.motionY > -0.15) return false
        for (k in 1..6) if (BwWorld.solid(f.down(k))) return false
        if (BwWorld.blockCount() == 0) return false
        // first choice: a block right under our feet, against anything solid next to that spot (also after a
        // knockback has thrown us away from where we were standing)
        for (k in 1..2) {
            val under = f.down(k)
            if (BwWorld.solid(under)) break
            val hasSide = listOf(EnumFacing.NORTH, EnumFacing.SOUTH, EnumFacing.EAST, EnumFacing.WEST, EnumFacing.DOWN).any { BwWorld.solid(under.offset(it)) }
            if (hasSide) {
                if (!clutching) { clutching = true; DebugLog.event("bedwars: fell off, clutching") }
                Movement.stopSprinting(); Movement.stopBackward(); Movement.clearLeftRight(); Movement.stopForward()
                BwActions.placeNow(under)
                return true
            }
        }
        val g = lastGround ?: return false
        // (25 ticks: a jump that comes up short spends ~10 ticks going up before it falls)
        if (p.ticksExisted - lastGroundTick > 60) return false
        if (BwWorld.eyes().distanceTo(BwWorld.center(g)) > 5.0 || p.posY < g.y - 4) {
            // knocked out of reach of where we stood: anything solid in reach we can put a block against,
            // under us or between us and the island; else steer back through the air toward the ground
            return clutchAnywhere(g)
        }
        if (!clutching) {
            clutching = true
            DebugLog.event("bedwars: fell off, clutching")
        }
        // a block against the side of the block we came off, on our side of it
        val face = nearestFace(g, f)
        val spot = g.offset(face)
        if (BwWorld.solid(spot)) return false
        BwWorld.holdBlocks()
        val hit = net.minecraft.util.Vec3(g.x + 0.5 + face.frontOffsetX * 0.5, g.y + 0.5, g.z + 0.5 + face.frontOffsetZ * 0.5)
        // click first (with last tick's aim), then turn
        if (BwActions.clickFace(g, face)) return true
        val off = BwAim.lookAt(hit, 45f)
        // no running further out while turning back; once facing the block, drift back toward it
        Movement.stopSprinting()
        Movement.stopBackward()
        Movement.clearLeftRight()
        if (off < 50f) Movement.startForward() else Movement.stopForward()
        // (one aim target only: two fighting each other whipped the camera about)
        return true
    }

    /** Thrown off (a hit, a fireball): place against any solid block in reach, or air-steer back toward [g]. */
    private fun clutchAnywhere(g: BlockPos): Boolean {
        val p = mc.thePlayer
        val f = BwWorld.feet()
        val eyes = BwWorld.eyes()
        if (p.posY < g.y - 12) return false // gone
        if (!clutching) { clutching = true; DebugLog.event("bedwars: knocked off, trying to get back") }
        var best: Pair<BlockPos, EnumFacing>? = null
        var bestScore = Double.MAX_VALUE
        for (dx in -4..4) for (dy in -4..1) for (dz in -4..4) {
            val b = f.add(dx, dy, dz)
            if (!BwWorld.solid(b)) continue
            for (face in EnumFacing.values()) {
                if (face == EnumFacing.DOWN) continue
                val spot = b.offset(face)
                if (BwWorld.solid(spot) || spot.y > f.y) continue // the new block has to end up below our feet
                val hit = net.minecraft.util.Vec3(b.x + 0.5 + face.frontOffsetX * 0.5, b.y + 0.5 + face.frontOffsetY * 0.5, b.z + 0.5 + face.frontOffsetZ * 0.5)
                if (eyes.distanceTo(hit) > 4.4) continue
                // best: straight under us, and close to where we'll be next
                val sx = spot.x + 0.5 - (p.posX + p.motionX * 3)
                val sz = spot.z + 0.5 - (p.posZ + p.motionZ * 3)
                val score = sx * sx + sz * sz + (f.y - 1 - spot.y).let { it * it * 0.5 }
                if (score < bestScore) { bestScore = score; best = Pair(b, face) }
            }
        }
        Movement.stopSprinting(); Movement.stopBackward(); Movement.clearLeftRight()
        val bf = best
        if (bf != null) {
            BwWorld.holdBlocks()
            val (b, face) = bf
            val hit = net.minecraft.util.Vec3(b.x + 0.5 + face.frontOffsetX * 0.5, b.y + 0.5 + face.frontOffsetY * 0.5, b.z + 0.5 + face.frontOffsetZ * 0.5)
            if (BwActions.clickFace(b, face)) return true
            BwAim.lookAt(hit, 60f)
            Movement.stopForward()
            return true
        }
        // nothing in reach: face the ground we came from and hold forward (air control brings a bit back)
        val off = BwAim.lookAt(net.minecraft.util.Vec3(g.x + 0.5, p.posY + p.eyeHeight - 0.3, g.z + 0.5), 60f)
        if (off < 60f) Movement.startForward() else Movement.stopForward()
        return true
    }

    private fun nearestFace(g: BlockPos, f: BlockPos): EnumFacing {
        val dx = f.x - g.x
        val dz = f.z - g.z
        return if (Math.abs(dx) >= Math.abs(dz)) (if (dx > 0) EnumFacing.EAST else EnumFacing.WEST)
               else (if (dz > 0) EnumFacing.SOUTH else EnumFacing.NORTH)
    }

    private var tapping = false

    /** We hit them: w-tap most hits (varied), sometimes an s-tap, sometimes nothing. */
    override fun onAttack() {
        if (!fighting) return
        if (sumoMode && !tapping) {
            val t = if (RandomUtils.randomBool()) 50 else 100
            Combat.wTap(t)
            tapping = true
            TimeUtils.setTimeout(fun () { tapping = false }, t)
            return
        }
        val r = RandomUtils.randomDoubleInRange(0.0, 1.0)
        if (r < MeleeBrain.wTapChance) {
            val t = RandomUtils.randomIntInRange(65, 150)
            Combat.wTap(t)
            tapping = true
            TimeUtils.setTimeout(fun () { tapping = false }, t)
        } else if (r < MeleeBrain.wTapChance + 0.08) {
            val t = RandomUtils.randomIntInRange(50, 90)
            Movement.stopForward()
            Combat.sTap(t)
            tapping = true
            TimeUtils.setTimeout(fun () {
                tapping = false
                if (fighting) Movement.startForward()
            }, t + RandomUtils.randomIntInRange(10, 40))
        }
    }

    private fun stopFight() {
        if (!fighting) return
        fighting = false
        if (sumoMode) { sumoMode = false; Combat.stopRandomStrafe() }
        Mouse.stopLeftAC()
        Mouse.stopTracking()
        Movement.clearAll()
        DebugLog.event("bedwars: fight over")
    }

    private fun go(s: Step) {
        if (s != step) DebugLog.event("bedwars: $step -> $s")
        if (s == Step.TO_SHOP) shopTripStart = 0L
        step = s
        if (s == Step.TO_BED) stuckCount = 0
        if (s != Step.TO_BED) towering = false
        if (s != Step.TO_BED && s != Step.BREAK_BED) Navigator.stealth = false
    }
}
