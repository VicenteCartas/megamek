/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.DoubleFunction;
import java.util.function.Function;

import jakarta.annotation.Nullable;
import megamek.client.ui.clientGUI.boardview.gpu.GpuBlastClouds.Cloud;
import megamek.client.ui.clientGUI.boardview.gpu.GpuBlastClouds.Flow;
import megamek.client.ui.clientGUI.boardview.gpu.GpuExplosionEffects.Look;
import megamek.common.NuclearDetonation;
import megamek.common.ResolvedAttack;
import megamek.common.board.Coords;
import megamek.common.equipment.AmmoType;
import megamek.common.equipment.EquipmentType;
import megamek.common.equipment.WeaponType;
import megamek.common.equipment.enums.BombType;
import megamek.common.planetaryConditions.Atmosphere;
import megamek.common.weapons.handlers.AreaEffectHelper;
import megamek.common.weapons.handlers.DamageFalloff;
import megamek.common.weapons.handlers.NukeStats;
import megamek.logging.MMLogger;
import org.megamek.render.math.MathUtils;
import org.megamek.render.math.Ray;
import org.megamek.render.math.Vector3;

/**
 * The ground blast of an artillery shell: a choreography of fire and smoke volumes, drawn by {@link GpuExplosionEffects},
 * that outlives the attack which caused it. An attack's own clock ends a third of a second after contact, but a shell's
 * fire, thrown earth and smoke column take several seconds to rise and drift away, so each blast keeps its own clock.
 *
 * <p>A shell that bursts in the ground is one short flash in a dark fountain of earth, whose dust hangs and drifts off:
 * one of several recorded flows ({@link GpuBlastClouds}), turned its own way, so that a barrage does not repeat itself.
 * A cluster round's bomblets lift one low carpet of dust between them.</p>
 *
 * <p>The blast stays in the target hex. The hexes around it that the shell also damages each take a piece of debris,
 * thrown on its own arc and landing at its own moment, which leaves a scorch mark sized for that ring's damage.</p>
 */
final class GpuArtilleryBlast {
    private static final MMLogger LOGGER = MMLogger.create(GpuArtilleryBlast.class);

    /**
     * The blast shapes: SHELL for a high-explosive one in the ground, FIREBALL for what burns in the open, CLUSTER for a
     * round that bursts in the air and scatters bomblets over its target hex and the ring around it, and MINES for a round that
     * opens above the hex it lands on and lets its mines drift down into that hex alone. DUD for a round that came down
     * without going off, a homing round with no TAG to follow; FUEL_AIR for a fuel-air round; STAR_SHELL for an
     * illumination round, bursting high over its target to hang its flare.
     */
    enum Style { SHELL, FIREBALL, CLUSTER, MINES, DUD, FUEL_AIR, STAR_SHELL, NUCLEAR }

    /** How long the slowest layer of a blast (its smoke) lasts. */
    static final float SECONDS = 5.5f;
    /** A nuclear round's blast lasts longer: its mushroom keeps rising after the shock front has crossed the board. */
    static final float NUCLEAR_SECONDS = 18;
    /** The recorded shell's dust has gone after so long; a larger one's takes longer ({@link #life}). */
    static final float SHELL_SECONDS = 9.5f;
    /**
     * The shock front crosses a blast area of {@link #SHOCK_HEXES} hexes or more in this time; a smaller blast's front
     * crosses its area quicker ({@link #shockSeconds}).
     */
    static final float SHOCK_SECONDS = 2.4f;
    private static final float SHOCK_HEXES = 40;
    /**
     * Blast seconds per second of the playback clock: the playback runs at half real time at 1x
     * ({@link UnitMotion.Speed#rate}), and a blast at 1x keeps real time.
     */
    static final float SECONDS_PER_PLAYBACK = (float) (1 / UnitMotion.Speed.NORMAL.rate);
    /** The nuclear type an artillery round's Davy Crockett-M warhead detonates as (doNuclearExplosion). */
    static final int DAVY_CROCKETT_TYPE = 1;
    /** So long burning fuel and its smoke are seen, however much of it there is, and the radius in metres the recorded fuel lay in. */
    private static final float FIRE_SECONDS = 9.5f, RECORDED_FUEL = 42;
    /** From this radius in hexes on a shell drives a ring of dust over the ground: the large Cruise Missiles'. */
    private static final int RING_HEXES = 3;
    /** At most this many blasts draw at once. A heavier barrage reuses the oldest blast's slot. */
    static final int MAX_BLASTS = 8;
    /** At most this many live nuclear blasts move the plants and spread their scorch (terrain-shocks.glsl). */
    static final int MAX_SHOCKS = 4;
    /** At most this many pieces of debris per blast: every hex of four rings, a Cruise Missile/120's R4. */
    static final int MAX_DEBRIS = 60;
    /** The damage of the largest mark outside the target hex: more than a Long Tom's first ring, some 5 m in radius. */
    private static final double LARGEST_RING_MARK = 20;
    /**
     * Artillery rounds that lay a minefield in the hex they land on (the server's deliverFASCAMMinefield and
     * deliverThunderVibraMinefield). Thunder Active-IV is listed for when it is implemented.
     */
    private static final Set<String> MINE_LAYING = Set.of("M_FASCAM", "M_VIBRABOMB_IV", "M_ACTIVE_IV");
    /** Rounds that do not explode on landing: they lay mines, screen with smoke or light the field. */
    private static final Set<String> NON_EXPLOSIVE = Set.of("M_FASCAM", "M_VIBRABOMB_IV", "M_ACTIVE_IV", "M_THUNDER",
          "M_THUNDER_ACTIVE", "M_THUNDER_AUGMENTED", "M_THUNDER_INFERNO", "M_THUNDER_VIBRABOMB", "M_SMOKE",
          "M_SMOKE_WARHEAD", "M_FLARE", "M_LASER_INHIB");
    /** Density points each mine drawn stands for: a density 20 field shows 8 mines, a density 5 one 2. */
    private static final float DENSITY_PER_MINE = 2.5f;
    private static final int FEWEST_MINES = 2;
    private static final int MOST_MINES = 12;
    /** The density of an Arrow IV FASCAM minefield, which does not follow its rack size. */
    private static final int ARROW_IV_DENSITY = 20;
    private static final int CLAN_ARROW_IV_DENSITY = 30;
    /** The density of the minefield the shader preview and review sheets drop: a Long Tom's FASCAM round. */
    private static final int PREVIEW_MINE_DENSITY = 25;
    /** A mine's radius, in hexes. */
    private static final float MINE_SIZE = .028f;
    /** Height of a minefield round's dispenser above its hex, in hexes: lower and quieter than a cluster air burst. */
    private static final float DISPENSER_HEXES = .9f;
    /** How far short of the hex centre the shell opens, in hexes, so its stream of mines passes over the middle. */
    private static final float DISPENSER_LEAD = .15f;
    /** How fast the opened shell carries on along its line of flight, in hexes a second. */
    private static final float DISPENSER_SPEED = 1.2f;
    /** Flight samples searched for the moment a round comes down to its opening height. */
    private static final int OPENING_SAMPLES = 64;
    /** Halvings that then pin that moment down. */
    private static final int OPENING_REFINEMENTS = 12;
    /**
     * The earliest share of its flight a round may open at: a flat path that never climbs past its opening height
     * would otherwise open by the launcher, so it opens over its target as before.
     */
    private static final float EARLIEST_OPENING = .5f;
    /** The heading of a blast drawn without an attack, such as in the shader preview: due east. Never modified. */
    private static final Vector3 DEFAULT_HEADING = new Vector3(1, 0, 0);
    /** Damage of the shell that draws at the reference size: a Sniper or an Arrow IV. */
    private static final float REFERENCE_DAMAGE = 20;
    /** The smallest and largest blasts, against the 20-damage one: a 7-damage round and a 32-damage one. */
    private static final float SMALLEST_SCALE = .35f;
    private static final float LARGEST_SCALE = 1.6f;
    /** Pieces a shell damaging only its own hex throws, all landing inside that hex. */
    private static final int TARGET_HEX_PIECES = 12;
    /** At most this many fragments land in one damaged hex; wide blasts share the debris budget more thinly. */
    private static final int MAX_FRAGMENTS_PER_HEX = 5;
    /** Any hex away from the board's edge: its neighbours sit at the same offsets as every other hex's. */
    private static final Coords LAYOUT_HEX = new Coords(10, 10);

    private static final Look BRIGHT_FIRE = new Look(.55f, 1, 0);
    private static final Look EARTH = new Look(-1, 0, .95f);
    /**
     * Seconds after landing a fuel-air round's dispersed fuel lights; its terrain changes show then too. Half a second
     * lets the spreading cloud read as fuel before it goes up.
     */
    static final float FUEL_AIR_IGNITION_SECONDS = .5f;
    /**
     * When a fuel-air round burns the ground: from a moment after it lights, as the flames hide the ground by then, one
     * hex after another from the middle on. A frame computes anew the ground that has just changed, all the hexes at once
     * were half the picture.
     */
    static final float FUEL_AIR_CHAR_SECONDS = FUEL_AIR_IGNITION_SECONDS + .25f, FUEL_AIR_CHAR_STEP = .02f;
    /** How strongly a fuel-air blast draws in thin air, where it does half damage. */
    private static final float THIN_AIR_INTENSITY = .65f;
    /** The hex a fuel-air blast drawn without an attack, such as in the shader preview, is laid out around. */
    private static final Coords PREVIEW_HEX = new Coords(6, 6);
    private static final Look SMOKE = new Look(.55f, 0, .2f);
    private static final Look DEBRIS = new Look(.8f, .3f, .6f);
    private static final Look PALE_SMOKE = new Look(0, 0, .1f);
    /** Darkest soot with no ember: a mine reads as a small solid dark shape. */
    private static final Look MINE = new Look(1, 0, 0);
    /** Height of a cluster round's air burst above its target, in hexes. */
    private static final float AIR_BURST_HEXES = 1.3f;
    /** A cluster round's damage that one bomblet stands for: a 20-damage hex gets five, a 5-damage hex two. */
    private static final float DAMAGE_PER_BOMBLET = 4;
    /** Bomblets drawn for each one the damage alone calls for. */
    private static final float BOMBLET_DENSITY = 2.4f;
    /** So many come down for each that leaves its mark on the ground. */
    private static final float BOMBLETS_PER_MARK = 1.6f;
    /** The cluster round the shader preview shows: a Long Tom's, 20/10 over one ring. */
    static final AreaEffect PREVIEW_CLUSTER = new AreaEffect(1, 20, 10, true);

    private final List<Blast> blasts = new ArrayList<>();
    /** How long the smoke of a wreck is seen, and that of ammunition that went off in a unit which goes on fighting. */
    private static final float WRECK_SECONDS = 6, COOK_OFF_SECONDS = 4.5f;
    /** The recorded wreck's fireball, about a hull whose middle is at this height, has this radius, in metres. */
    private static final float WRECK_RADIUS = 9, WRECK_HULL = 7.6f;

    /** A unit that blew up, or ammunition that went off in one: a fireball out of the hull and the smoke that drifts off after it. */
    private static final class Wreck {
        final Object source;
        final Vector3 hull;
        /** Beside the recorded one. */
        final float size;
        final float lasts;
        final int seed;
        float seconds;

        Wreck(Object source, Vector3 hull, float size, float lasts, int seed) {
            this.source = source;
            this.hull = hull;
            this.size = size;
            this.lasts = lasts;
            this.seed = seed;
        }

        /** A smaller fire burns faster. Its first frame shows the flash in the hull already. */
        float clock() { return .04f + seconds / (float) Math.sqrt(size); }
    }
    /** All of them, since each is reported on every frame of its death: of too many at once, only the clouds that fit are drawn. */
    private final List<Wreck> wrecks = new ArrayList<>();
    /** How fuel-air rounds burn in the board's atmosphere, which the rules and this blast both follow. */
    private AreaEffectHelper.FuelAirStrength fuelAirStrength = AreaEffectHelper.FuelAirStrength.FULL;
    private final Vector3 point = new Vector3();
    private final Vector3 axis = new Vector3();
    private final Vector3 burst = new Vector3();

    /**
     * The area a shell damages, as the Artillery Ordnance Table gives it: a Long Tom's high-explosive round is
     * 25/15/5 (R2), so {@code damage} 25 in the target hex, {@code falloff} 10 less for each ring, {@code hexRadius} 2.
     *
     * @param hexRadius rings of hexes around the target that take damage
     * @param damage    damage in the target hex
     * @param falloff   damage lost for each ring outward
     * @param cluster   whether the round scatters bomblets instead of blasting once
     */
    record AreaEffect(int hexRadius, int damage, int falloff, boolean cluster) {
        static final AreaEffect TARGET_HEX_ONLY = new AreaEffect(0, 0, 10, false);

        /** The damage a hex {@code ring} rings out takes, never below 1 so its mark stays visible. */
        int ringDamage(int ring) { return Math.max(1, damage - falloff * ring); }
    }

    /**
     * One piece of debris, thrown at one hex.
     *
     * @param offsetX how far east of the target hex's centre it lands, in world units
     * @param offsetY how far north of the target hex's centre it lands, in world units
     * @param ring    the ring of hexes it lands in: 0 is the target hex
     * @param launch  seconds after contact it leaves the crater
     * @param flight  seconds it spends in the air
     * @param marksGround whether it leaves a scorch mark where it lands: one piece per damaged hex does, so a dense
     *                    spray does not turn into a dense carpet of marks
     */
    record Piece(float offsetX, float offsetY, int ring, float launch, float flight, boolean marksGround) {
        float landing() { return launch + flight; }
    }

    /** One shell's blast, as captured at contact, with its own clock in seconds. */
    private static final class Blast {
        final Vector3 ground = new Vector3();
        final float size;
        final AreaEffect area;
        final Style style;
        final int key;
        /** The shot, {@code null} for a blast drawn without one. */
        final ResolvedAttack.Shot profile;
        /** The attack that landed the shell, {@code null} for a blast drawn without one. */
        final UnitAttack attack;
        /** The hex the shell landed in, {@code null} for a blast drawn without an attack. */
        final Coords targetHex;
        /**
         * The seed its shapes are drawn with: a minefield round's is its hex's, so its mines lie where the mines
         * drawn for the minefield afterwards lie, in the same shapes; any other blast's is its key.
         */
        final int drawSeed;
        final List<Piece> pieces;
        /** Where each piece lands, on the terrain where it could be found, else level with the crater. */
        final List<Vector3> landings;
        /** Whether each landing was found on the terrain, which a scorch mark needs. */
        final boolean[] onTerrain;
        /** The shell's direction of travel across the ground, which a minefield round's mines stream out along. */
        final Vector3 heading;
        /**
         * Where the round opened in the air, its flight having ended there; {@code null} when it came down to the
         * ground, and a cluster burst or minefield dispenser opens above its target as drawn without a flight.
         */
        final Vector3 opening;
        /** How strongly it draws: 1, or less for a fuel-air round in thin air. */
        final float intensity;
        float seconds;
        /** One bit per piece of debris that has landed, whether or not it left a mark; any radius has room. */
        final java.util.BitSet landed = new java.util.BitSet();
        int marks;
        boolean marksReported;
        /** A nuclear round's stats (its blast area, crater), null for every other round. */
        NukeStats nuke;
        /**
         * What a server-confirmed blast is (GpuArtilleryBlast#nuclear, #explosion): an orbital bombardment's has no
         * mushroom cloud but a lance of fire from the sky, a conventional explosion's a fireball and its ring. Null for
         * a round's blast.
         */
        megamek.common.NuclearDetonation.Kind kind;
        /** How far the ground its cloud stands on lies over the floor of its crater, unknown until its first cloud. */
        float crater = Float.NaN;
        /** Its scorch has been handed to the terrain (scorches). */
        boolean scorched;

        Blast(Vector3 ground, @Nullable Vector3 opening, @Nullable ResolvedAttack.Shot profile,
              @Nullable UnitAttack attack, int key, AreaEffectHelper.FuelAirStrength fuelAirStrength,
              @Nullable NukeStats scheduledNuke) {
            this.ground.set(ground);
            this.opening = opening == null ? null : opening.cpy();
            this.profile = profile;
            this.attack = attack;
            this.key = key;
            size = size(profile);
            area = areaEffect(weaponName(attack), profile);
            boolean fuelAir = isFuelAir(profile);
            // A fuel-air round in vacuum or thinner than thin air does nothing, as the rules say: a dud.
            boolean noFuelAirBurn = fuelAir && (fuelAirStrength == AreaEffectHelper.FuelAirStrength.NONE);
            style = scheduledNuke != null ? Style.NUCLEAR : (isDud(profile) || noFuelAirBurn) ? Style.DUD : isStarShell(profile) ? Style.STAR_SHELL
                  : laysMines(profile) ? Style.MINES : area.cluster() ? Style.CLUSTER : fuelAir ? Style.FUEL_AIR
                  : style(profile);
            intensity = (fuelAirStrength == AreaEffectHelper.FuelAirStrength.HALF) && fuelAir ? THIN_AIR_INTENSITY : 1;
            targetHex = landingHex(profile, attack);
            drawSeed = ((style == Style.MINES) && (targetHex != null)) ? hexSeed(targetHex) : key;
            pieces = switch (style) {
                case MINES -> mines(drawSeed, minesFor(minefieldDensity(weaponName(attack), profile)));
                case CLUSTER -> bomblets(area, key);
                case DUD, STAR_SHELL, NUCLEAR -> List.of();
                case FUEL_AIR -> fuelAirHexes(targetHex, area.hexRadius());
                default -> debrisPieces(targetHex, area.hexRadius(), key);
            };
            nuke = scheduledNuke != null ? scheduledNuke : style == Style.NUCLEAR ? nuclearStats(profile) : null;
            Vector3 hexCentre = targetHex == null ? ground : BoardGeometry.center(targetHex, 0);
            heading = attack == null ? DEFAULT_HEADING
                  : heading(BoardGeometry.center(attack.event.attacker().location().coords(), 0), hexCentre);
            landings = new ArrayList<>(pieces.size());
            onTerrain = new boolean[pieces.size()];
            for (int index = 0; index < pieces.size(); index++) {
                Piece piece = pieces.get(index);
                float x = hexCentre.x + piece.offsetX();
                float y = hexCentre.y + piece.offsetY();
                Vector3 terrain = attack == null || attack.landscape == null ? null
                      : terrain(attack.landscape, x, y, ground.z);
                onTerrain[index] = terrain != null;
                landings.add(terrain != null ? terrain : new Vector3(x, y, ground.z));
            }
        }
    }

    /**
     * The hex a round came down on: where the server placed it, which for a round that missed is the hex it drifted to,
     * else the hex it was fired at. Its bomblets, debris, mines and burning hexes all lie around this hex; nothing is
     * drawn at the hex a missed round was aimed at.
     *
     * @return the hex, or {@code null} for a blast drawn without an attack
     */
    static @Nullable Coords landingHex(@Nullable ResolvedAttack.Shot profile, @Nullable UnitAttack attack) {
        if (attack == null) {
            return null;
        }
        boolean isPlacedByServer = (profile != null) && (profile.impact() != null);
        return isPlacedByServer ? profile.impact().coords() : attack.event.destination().coords();
    }

    /**
     * The hexes a round damages: the hex it came down on ({@link #landingHex}) and every ring of its area effect around
     * it ({@link #areaEffect}), on the board or off it; none for a blast drawn without an attack.
     */
    static List<Coords> blastArea(@Nullable UnitAttack attack, @Nullable ResolvedAttack.Shot profile) {
        Coords landing = landingHex(profile, attack);
        return landing == null ? List.of()
              : landing.allAtDistanceOrLess(areaEffect(weaponName(attack), profile).hexRadius());
    }

    /**
     * Whether the round's blast is known while it flies: the server placed its landing and it goes off there, as a dud
     * and a fuel-air round with no air to burn in do not.
     */
    static boolean blastsWherePlaced(@Nullable ResolvedAttack.Shot profile, AreaEffectHelper.FuelAirStrength fuelAir) {
        return explodes(profile) && !isDud(profile) && (profile.impact() != null)
              && !(isFuelAir(profile) && (fuelAir == AreaEffectHelper.FuelAirStrength.NONE));
    }

    /**
     * Whether the shot's landing should draw a blast: an artillery round, but not one that lays mines, screens with
     * smoke or lights the field, which keep their own presentation.
     */
    static boolean explodes(@Nullable ResolvedAttack.Shot profile) {
        if (profile == null || (!profile.artillery() && nuclearStats(profile) == null)) { return false; }
        for (String munition : profile.munitions()) {
            if (NON_EXPLOSIVE.contains(munition)) { return false; }
        }
        return true;
    }

    /** Whether the shot is an artillery round that lays a minefield in the hex it lands on. */
    static boolean laysMines(@Nullable ResolvedAttack.Shot profile) {
        if (profile == null || !profile.artillery()) { return false; }
        for (String munition : profile.munitions()) {
            if (MINE_LAYING.contains(munition)) { return true; }
        }
        return false;
    }

    /** Whether the shot's landing is drawn here at all: a blast, a cluster round or a minefield being laid. */
    static boolean drawsLanding(@Nullable ResolvedAttack.Shot profile) {
        return explodes(profile) || laysMines(profile) || isStarShell(profile);
    }

    /** Whether the round is an illumination round (a star shell), which bursts high to hang a flare. */
    static boolean isStarShell(@Nullable ResolvedAttack.Shot profile) {
        return (profile != null) && profile.artillery() && profile.munitions().contains("M_FLARE");
    }

    /** Whether the landing leaves no single crater: a cluster round's bomblets, or mines, which make none. */
    static boolean leavesNoCrater(@Nullable String weaponName, @Nullable ResolvedAttack.Shot profile) {
        return laysMines(profile) || scattersBomblets(weaponName, profile) || isDud(profile) || isFuelAir(profile)
              || isStarShell(profile);
    }

    /** Whether the round is a fuel-air round that goes off: it burns every hex in its radius rather than digging. */
    static boolean isFuelAir(@Nullable ResolvedAttack.Shot profile) {
        return explodes(profile) && profile.munitions().contains("M_FAE") && !isDud(profile);
    }

    /** Sets how fuel-air rounds burn in the board's atmosphere ({@link AreaEffectHelper#fuelAirStrength}). */
    void setFuelAirStrength(AreaEffectHelper.FuelAirStrength strength) {
        fuelAirStrength = strength;
    }

    /**
     * Whether the round came down without going off: an explosive artillery round the server sent as dealing no
     * damage, which it does only for a homing round with no TAG to follow. It throws up dirt and leaves no crater.
     */
    static boolean isDud(@Nullable ResolvedAttack.Shot profile) {
        return explodes(profile) && nuclearStats(profile) == null && (profile.damagePerHit() == 0);
    }

    /**
     * The radius, in world units, of the blast of this shell. A 20-damage shell spans about a hex; lighter and heavier
     * shells scale in step with their damage, so a Long Tom (25) draws well over a Thumper (15) and over three times a
     * Thumper Cannon (5), within limits that keep a cannon round visible and a Long Tom on the map.
     */
    static float size(@Nullable ResolvedAttack.Shot profile) {
        double damage = profile == null || profile.damagePerHit() <= 0 ? REFERENCE_DAMAGE : profile.damagePerHit();
        float scale = Math.clamp((float) (damage / REFERENCE_DAMAGE), SMALLEST_SCALE, LARGEST_SCALE);
        if (nuclearStats(profile) != null) { scale = 2.5f; }
        else if (profile != null && profile.munitions().contains("M_FAE")) { scale *= 1.3f; }
        return BoardGeometry.height() * .55f * scale;
    }

    /**
     * The shape of the blast: a nuclear round always mushrooms, a fuel-air round burns as one, and anti-air rounds and
     * inferno bombs burn as a fireball.
     */
    static Style style(@Nullable ResolvedAttack.Shot profile) {
        Set<String> munitions = profile == null ? Set.of() : profile.munitions();
        if (nuclearStats(profile) != null) { return Style.NUCLEAR; }
        if (munitions.contains("M_FAE")) { return Style.FUEL_AIR; }
        if (munitions.contains("M_ADA") || munitions.contains("M_INFERNO") || munitions.contains("M_INFERNO_IV")) { return Style.FIREBALL; }
        return Style.SHELL;
    }

    /** Uses the server-observed ammunition type, retaining support for older Davy Crockett profiles. */
    static @Nullable NukeStats nuclearStats(@Nullable ResolvedAttack.Shot profile) {
        if (profile == null) { return null; }
        Integer type = profile.nuclearType();
        if (type == null && profile.munitions().contains("M_DAVY_CROCKETT_M")) { type = DAVY_CROCKETT_TYPE; }
        return type == null ? null : AreaEffectHelper.getNukeStats(type);
    }

    /**
     * Which recorded flows the event's clouds are played from. Whatever is shot at can blow up, so the first attack of a game loads
     * those of wrecks, collapses and shells.
     */
    static GpuBlastClouds.Recordings recordings(BoardScene.Animation event) {
        if (event instanceof BoardScene.Detonation) { return GpuBlastClouds.Recordings.ALL; }
        if (event instanceof BoardScene.TileTransition change && !change.collapses().isEmpty()) { return GpuBlastClouds.Recordings.SHELLS; }
        if (!(event instanceof BoardScene.Combat attack)) { return GpuBlastClouds.Recordings.NONE; }
        var shot = attack.result().shot();
        return !drawsLanding(shot) || isStarShell(shot) || style(shot) == Style.SHELL && areaEffect(attack.result().equipmentName(), shot).hexRadius() < RING_HEXES
              ? GpuBlastClouds.Recordings.SHELLS : GpuBlastClouds.Recordings.ALL;
    }

    /** Where an artillery shell came down; null for any other attack. */
    static @Nullable Coords landing(ResolvedAttack result) {
        var shot = result.shot();
        return shot != null && shot.artillery() && shot.impact() != null ? shot.impact().coords() : null;
    }

    /** The hex an attack strikes: where its shell came down, or its target's. */
    static Coords impact(ResolvedAttack result) {
        var landing = landing(result);
        return landing == null ? result.target().coords() : landing;
    }

    /**
     * The area the shell damages, with the R value of the Artillery Ordnance Table: 0 is the target hex alone, 2 is a
     * Long Tom's target hex and the two rings around it. It is asked of the same rule the server deals the damage with,
     * for the round whose munitions the shot carried, or for a dropped bomb (its mount fires the landing).
     *
     * @param weaponName the internal name of the weapon that fired or the bomb dropped, or {@code null} when unknown
     * @param profile    the shot, or {@code null} when unknown
     *
     * @return the area; {@link AreaEffect#TARGET_HEX_ONLY} when the weapon or its round cannot be found
     */
    static AreaEffect areaEffect(@Nullable String weaponName, @Nullable ResolvedAttack.Shot profile) {
        if (weaponName == null || profile == null) { return AreaEffect.TARGET_HEX_ONLY; }
        if (EquipmentType.get(weaponName) instanceof BombType bomb) {
            DamageFalloff falloff = AreaEffectHelper.calculateDamageFallOff(bomb, 0, false);
            return new AreaEffect(Math.max(0, falloff.radius), falloff.damage, falloff.falloff,
                  falloff.clusterMunitionsFlag);
        }
        if (!(EquipmentType.get(weaponName) instanceof WeaponType weapon)) {
            LOGGER.debug("[ArtilleryBlast] {} is not a weapon, the blast stays in its hex", weaponName);
            return AreaEffect.TARGET_HEX_ONLY;
        }
        // It sets its hex and the ring around it on fire (TWGameManager#deliverArtilleryInferno).
        if (profile.munitions().contains("M_INFERNO_IV")) { return new AreaEffect(1, (int) profile.damagePerHit(), 0, false); }
        AmmoType round = round(weapon, profile.munitions());
        if (round == null) {
            LOGGER.debug("[ArtilleryBlast] no {} round carries {}, the blast stays in its hex", weaponName,
                  profile.munitions());
            return AreaEffect.TARGET_HEX_ONLY;
        }
        DamageFalloff falloff = AreaEffectHelper.calculateDamageFallOff(round, 0, false);
        // A homing round strikes the unit it homes on and splashes only that unit's hex
        // (ArtilleryWeaponDistantHomingHandler), not the ring around it.
        boolean isHoming = profile.munitions().contains("M_HOMING");
        int radius = isHoming ? 0 : Math.max(0, falloff.radius);
        return new AreaEffect(radius, falloff.damage, falloff.falloff, falloff.clusterMunitionsFlag);
    }

    /**
     * The round of the weapon's ammunition family whose munitions are exactly those the shot carried. Every Cruise Missile is of one
     * family: there the size decides too.
     */
    private static @Nullable AmmoType round(WeaponType weapon, Set<String> munitions) {
        AmmoType standard = null;
        List<AmmoType> rounds = AmmoType.getMunitionsFor(weapon.getAmmoType());
        if (rounds == null) {
            // An aircraft's Arrow IV homing missile, for one, has no list of munitions to choose from.
            LOGGER.debug("[ArtilleryBlast] {} has no munitions list, its round is unknown", weapon.getInternalName());
            return null;
        }
        for (AmmoType candidate : rounds) {
            if (candidate.getAmmoType() == AmmoType.AmmoTypeEnum.CRUISE_MISSILE && candidate.getRackSize() != weapon.getRackSize()) { continue; }
            Set<String> names = new HashSet<>();
            for (AmmoType.Munitions munition : candidate.getMunitionType()) { names.add(munition.name()); }
            if (names.equals(munitions)) { return candidate; }
            if (standard == null && names.contains("M_STANDARD")) { standard = candidate; }
        }
        // A shot captured without its munitions is a standard round.
        return munitions.isEmpty() ? standard : null;
    }

    /**
     * The debris a shell throws: a spray of small fragments at every hex of every ring it damages, each landing
     * somewhere inside its hex and at its own moment, the outer rings a little later than the inner ones. Each hex
     * takes as many fragments as the budget allows, up to five, and the first of them leaves the hex's scorch mark. A
     * shell that damages only its own hex throws a spray that stays inside it.
     *
     * @param target the target hex, or {@code null} for a blast drawn without an attack, laid out around a fixed hex
     */
    static List<Piece> debrisPieces(@Nullable Coords target, int hexRadius, int seed) {
        List<Piece> pieces = new ArrayList<>();
        float hex = BoardGeometry.height();
        if (hexRadius == 0) {
            for (int piece = 0; piece < TARGET_HEX_PIECES; piece++) {
                float bearing = piece * 2.399963f + random(seed, piece + 200);
                float distance = hex * (.1f + .3f * random(seed, piece + 220));
                pieces.add(new Piece(MathUtils.cos(bearing) * distance, MathUtils.sin(bearing) * distance, 0,
                      launch(seed, piece), fragmentFlight(0, seed, piece), false));
            }
            return pieces;
        }
        int hexes = 3 * hexRadius * (hexRadius + 1);
        int perHex = Math.clamp(MAX_DEBRIS / hexes, 1, MAX_FRAGMENTS_PER_HEX);
        Coords middle = target == null ? LAYOUT_HEX : target;
        Vector3 centre = BoardGeometry.center(middle, 0);
        for (int ring = 1; ring <= hexRadius; ring++) {
            for (Coords coords : middle.allAtDistance(ring)) {
                Vector3 hexCentre = BoardGeometry.center(coords, 0);
                for (int fragment = 0; fragment < perHex; fragment++) {
                    int piece = pieces.size();
                    if (piece == MAX_DEBRIS) { return pieces; }
                    // Somewhere in the hex rather than its exact centre, so neither the spray nor the marks form a
                    // neat grid. Within a circle that fits inside the hex, so no fragment strays into a neighbour.
                    // A hex is always marked at the same place, some way off its middle: six marks around a shell's
                    // own crater would else read as a hexagon.
                    boolean marks = fragment == 0;
                    int place = marks ? hexSeed(coords) : seed + piece;
                    float spread = hex * (marks ? .14f + .2f * random(place, 300) : .4f * (float) Math.sqrt(random(place, 300)));
                    float bearing = random(place, 320) * MathUtils.PI2;
                    float offsetX = hexCentre.x - centre.x + MathUtils.cos(bearing) * spread;
                    float offsetY = hexCentre.y - centre.y + MathUtils.sin(bearing) * spread;
                    float flight = fragmentFlight(ring, seed, piece);
                    pieces.add(new Piece(offsetX, offsetY, ring, launch(seed, piece), flight, marks));
                }
            }
        }
        return pieces;
    }

    /**
     * The bomblets of a cluster round: a few in every hex it damages, more where it deals more damage, each landing
     * somewhere inside its hex. They leave the casing over a quarter second and fall for different times, so their
     * pops ripple across the area for about a second instead of going off together.
     */
    static List<Piece> bomblets(AreaEffect area, int seed) {
        List<Piece> pieces = new ArrayList<>();
        float hex = BoardGeometry.height();
        Vector3 centre = BoardGeometry.center(LAYOUT_HEX, 0);
        for (int ring = 0; ring <= area.hexRadius(); ring++) {
            List<Coords> hexes = ring == 0 ? List.of(LAYOUT_HEX) : LAYOUT_HEX.allAtDistance(ring);
            // The ring's whole share, spread as evenly as whole bomblets allow: a share of 4.5 per hex gives three
            // hexes five and three hexes four, rather than rounding every hex the same way.
            int ringTotal = Math.round(bombletsPerHex(area.ringDamage(ring)) * hexes.size());
            for (int hexIndex = 0; hexIndex < hexes.size(); hexIndex++) {
                Vector3 hexCentre = BoardGeometry.center(hexes.get(hexIndex), 0);
                int inHex = ringTotal / hexes.size() + (hexIndex < ringTotal % hexes.size() ? 1 : 0);
                for (int bomblet = 0; bomblet < inHex; bomblet++) {
                    int piece = pieces.size();
                    if (piece == MAX_DEBRIS) { return pieces; }
                    // Up to the hex's borders, in one of the three diamonds it is made of. A sequence that fills its gaps keeps
                    // them from crowding in one place.
                    float along = hex * .55f * ((random(seed, 400 + ring * 20 + hexIndex) + piece * .7548777f) % 1);
                    float aside = hex * .55f * ((random(seed, 420 + ring * 20 + hexIndex) + piece * .5698403f) % 1);
                    float turn = 120 * ((piece + (int) (3 * random(seed, 440 + ring * 20 + hexIndex))) % 3);
                    float offsetX = hexCentre.x - centre.x + MathUtils.cosDeg(turn) * along + MathUtils.cosDeg(turn + 120) * aside;
                    float offsetY = hexCentre.y - centre.y + MathUtils.sinDeg(turn) * along + MathUtils.sinDeg(turn + 120) * aside;
                    float release = .08f + .25f * random(seed, piece + 440);
                    float fall = .35f + .3f * random(seed, piece + 460);
                    pieces.add(new Piece(offsetX, offsetY, ring, release, fall, bomblet * BOMBLETS_PER_MARK < inHex));
                }
            }
        }
        return pieces;
    }

    /**
     * The mines of a minefield round: a handful that drift down into the hex the round landed on, never into a
     * neighbour, spread over most of it. They leave the dispenser over a quarter second and fall slowly, settling over
     * about a second. A smaller count draws the first mines of the same seed's larger one, so a minefield thinned by
     * detonations loses mines rather than moving them.
     *
     * @param count the number of mines, from {@link #minesFor(int)}
     */
    static List<Piece> mines(int seed, int count) {
        List<Piece> pieces = new ArrayList<>();
        float hex = BoardGeometry.height();
        for (int mine = 0; mine < count; mine++) {
            float bearing = mine * 2.399963f + random(seed, mine + 500);
            // Inside a circle that fits the hex, spread evenly over it rather than crowding its centre.
            float out = hex * .4f * (float) Math.sqrt(MathUtils.lerp(.05f, 1, random(seed, mine + 520)));
            // They leave in turn over a quarter second, so the shell trails them out as a stream.
            float release = .05f + .25f * mine / Math.max(1, count - 1) + .02f * random(seed, mine + 540);
            float fall = .8f + .4f * random(seed, mine + 560);
            pieces.add(new Piece(MathUtils.cos(bearing) * out, MathUtils.sin(bearing) * out, 0, release, fall, false));
        }
        return pieces;
    }

    /**
     * The density of the minefield a minefield round lays, as the server works it out: the rack size of its shell,
     * except an Arrow IV's, which lays 20 from an Inner Sphere launcher and 30 from a Clan one.
     *
     * @param weaponName the internal name of the weapon that fired, or {@code null} when unknown
     * @param profile    the shot, or {@code null} when unknown
     */
    static int minefieldDensity(@Nullable String weaponName, @Nullable ResolvedAttack.Shot profile) {
        if ((weaponName != null) && (EquipmentType.get(weaponName) instanceof WeaponType weapon)
              && (weapon.getAmmoType() == AmmoType.AmmoTypeEnum.ARROW_IV)) {
            return weapon.isClan() ? CLAN_ARROW_IV_DENSITY : ARROW_IV_DENSITY;
        }
        return profile == null ? 0 : profile.rackSize();
    }

    /** The internal name of the weapon that fired the attack, or {@code null} for a blast drawn without one. */
    private static @Nullable String weaponName(@Nullable UnitAttack attack) {
        return attack == null ? null : attack.event.result().equipmentName();
    }

    /**
     * The mines drawn for a minefield of {@code density}: one for every {@link #DENSITY_PER_MINE} points, at least
     * {@link #FEWEST_MINES} and at most {@link #MOST_MINES}. A minefield round's drop takes the density of the field it
     * lays ({@link #minefieldDensity}), so it shows as many mines as then lie in the hex.
     */
    static int minesFor(int density) {
        return Math.clamp(Math.round(density / DENSITY_PER_MINE), FEWEST_MINES, MOST_MINES);
    }

    /**
     * Bomblets for a hex taking {@code damage}, on average: one for about every four points, at least two and at most
     * five, then half as many again ({@link #BOMBLET_DENSITY}) so the area reads as densely covered.
     */
    static float bombletsPerHex(int damage) {
        return Math.clamp(Math.round(damage / DAMAGE_PER_BOMBLET), 2, 5) * BOMBLET_DENSITY;
    }

    /** Whether the shot is a cluster round, which scatters bomblets and leaves no single crater. */
    static boolean scattersBomblets(@Nullable String weaponName, @Nullable ResolvedAttack.Shot profile) {
        return explodes(profile) && areaEffect(weaponName, profile).cluster();
    }

    /** Fragments leave the burst within its first tenth of a second. */
    private static float launch(int seed, int piece) {
        return .02f + .08f * random(seed, piece + 240);
    }

    /** Seconds a fragment flies to a hex {@code ring} rings out: a fraction of a second, a little longer farther out. */
    private static float fragmentFlight(int ring, int seed, int piece) {
        return .07f + .1f * ring + .06f * random(seed, piece + 260);
    }

    /**
     * Starts the blast of a shell landing at {@code ground}. The impact is reported on every frame of the attack's
     * contact window, so a {@code key} already blasting is ignored.
     *
     * @param attack the attack that landed the shell, which names the weapon, the target hex and the terrain for the
     *               debris, or {@code null} for a blast with none of them
     */
    void detonate(Vector3 ground, @Nullable ResolvedAttack.Shot profile, @Nullable UnitAttack attack, int key) {
        detonate(ground, null, profile, attack, key);
    }

    /**
     * Starts the blast of a round that opened in the air at {@code opening}, its flight ended there, over its target
     * at {@code ground}: a cluster round bursts and a minefield round's dispenser opens at that point.
     *
     * @param opening where the round opened, or {@code null} for a round that came down to the ground
     */
    Style detonate(Vector3 ground, @Nullable Vector3 opening, @Nullable ResolvedAttack.Shot profile,
          @Nullable UnitAttack attack, int key) {
        return detonate(ground, opening, profile, attack, key, null);
    }

    /** Scheduled stock/custom strike using its server-resolved blast parameters, with no invented weapon or unit. */
    void detonateNuclear(Vector3 ground, NukeStats stats, int key) {
        detonateNuclear(ground, stats, key, megamek.common.NuclearDetonation.Kind.NUCLEAR);
    }

    /** With {@code orbital} an orbital bombardment's: a lance of fire from the sky instead of a mushroom cloud. */
    void detonateNuclear(Vector3 ground, NukeStats stats, int key, megamek.common.NuclearDetonation.Kind kind) {
        detonate(ground, null, null, null, key, stats);
        for (Blast blast : blasts) {
            if (blast.key == key) { blast.kind = kind; }
        }
    }

    private Style detonate(Vector3 ground, @Nullable Vector3 opening, @Nullable ResolvedAttack.Shot profile,
          @Nullable UnitAttack attack, int key, @Nullable NukeStats scheduledNuke) {
        for (Blast blast : blasts) {
            if (blast.key == key) { return blast.style; }
        }
        if (blasts.size() == MAX_BLASTS) {
            // A nuclear front times what it brings down: the oldest other blast makes way first.
            Blast oldest = blasts.stream().filter(blast -> !nuclear(blast)).findFirst().orElse(blasts.getFirst());
            LOGGER.debug("[ArtilleryBlast] {} blasts already drawing, the oldest makes way", MAX_BLASTS);
            blasts.remove(oldest);
        }
        var blast = new Blast(ground, opening, profile, attack, key, fuelAirStrength, scheduledNuke);
        blasts.add(blast);
        LOGGER.info("[ArtilleryBlast] {} blast of radius {} with {} pieces of debris over R{} at {}", blast.style,
              blast.size, blast.pieces.size(), blast.area.hexRadius(), ground);
        return blast.style;
    }

    /**
     * How far above its target a round opens in the air: a cluster round bursts at {@link #AIR_BURST_HEXES} and a
     * minefield round's dispenser opens at {@link #DISPENSER_HEXES}. A round that bursts on the ground opens at none.
     *
     * @param weaponName the internal name of the weapon that fired, or {@code null} when unknown
     * @param profile    the shot, or {@code null} when unknown
     *
     * @return the height in board units, {@code 0} for a round that comes down to the ground
     */
    static float openingHeight(@Nullable String weaponName, @Nullable ResolvedAttack.Shot profile) {
        if (laysMines(profile)) {
            return BoardGeometry.height() * DISPENSER_HEXES;
        }
        if (scattersBomblets(weaponName, profile)) {
            return BoardGeometry.height() * AIR_BURST_HEXES;
        }
        if (isStarShell(profile)) {
            return BoardGeometry.height() * GpuStarShells.HANG_HEXES;
        }
        return 0;
    }

    /**
     * The share of its flight at which a round coming down onto {@code aim} reaches {@code height} above it, where it
     * opens and its flight ends.
     *
     * @param path   the round's position at each share of its flight, from {@code 0} to {@code 1}
     * @param aim    where the flight would end on the ground
     * @param height the opening height above {@code aim}, from {@link #openingHeight}
     *
     * @return the share of the flight, or {@code -1} when the round opens on the ground: no opening height, or a
     *       flight that does not come down from above it in its second half
     */
    static float openingProgress(DoubleFunction<Vector3> path, Vector3 aim, float height) {
        if (height <= 0) {
            return -1;
        }
        float level = aim.z + height;
        // The last sample still above the opening height; the flight comes down through it after that.
        int above = -1;
        for (int sample = OPENING_SAMPLES; sample >= 0; sample--) {
            if (path.apply((double) sample / OPENING_SAMPLES).z >= level) {
                above = sample;
                break;
            }
        }
        if ((above < 0) || (above == OPENING_SAMPLES)) {
            return -1;
        }
        float high = (float) above / OPENING_SAMPLES;
        float low = (float) (above + 1) / OPENING_SAMPLES;
        for (int refinement = 0; refinement < OPENING_REFINEMENTS; refinement++) {
            float middle = (high + low) / 2;
            if (path.apply(middle).z >= level) {
                high = middle;
            } else {
                low = middle;
            }
        }
        return high < EARLIEST_OPENING ? -1 : high;
    }

    /** Ages every blast and retires those whose smoke has cleared. */
    void advance(float seconds) {
        for (Blast blast : blasts) { blast.seconds += seconds; }
        blasts.removeIf(blast -> blast.seconds >= life(blast));
        for (Wreck wreck : wrecks) { wreck.seconds += seconds; }
        wrecks.removeIf(wreck -> wreck.seconds >= wreck.lasts);
    }

    /**
     * Blows up a unit, or some ammunition in one that goes on fighting ({@code cookOff}): a fireball of {@code radius} world units about
     * {@code hull}. Its {@code source} reports it on every frame of its attack, and blows it up once.
     */
    void wreck(Object source, Vector3 hull, float radius, boolean cookOff, int seed) {
        if (wrecks.stream().anyMatch(wreck -> wreck.source == source)) { return; }
        wrecks.add(new Wreck(source, hull.cpy(), radius / BoardRelief.metres(WRECK_RADIUS), cookOff ? COOK_OFF_SECONDS : WRECK_SECONDS, seed));
    }

    /** How long a blast is seen. */
    private static float life(Blast blast) {
        return nuclear(blast) ? NUCLEAR_SECONDS : blast.style == Style.SHELL ? SHELL_SECONDS * (float) Math.sqrt(shellScale(blast.profile))
              : blast.style == Style.CLUSTER ? SHELL_SECONDS : fire(blast) > 0 ? FIRE_SECONDS : SECONDS;
    }

    /**
     * How large a blast's burning fuel is beside the recorded one, 0 where none burns: a fuel-air round's covers its radius, less
     * of it in thin air, and so does an Arrow IV's inferno; that of a tank, an ammunition store or an inferno bomb grows with the root of its damage.
     */
    private static float fire(Blast blast) {
        if (blast.style == Style.FUEL_AIR || blast.style == Style.FIREBALL && blast.area.hexRadius() > 0) { return .95f * (blast.area.hexRadius() + .6f) * BoardGeometry.height() / BoardRelief.metres(1) / RECORDED_FUEL * blast.intensity; }
        boolean explosion = blast.nuke != null && !nuclear(blast);
        if (!explosion && blast.style != Style.FIREBALL) { return 0; }
        double damage = explosion ? blast.nuke.baseDamage : blast.profile == null || blast.profile.damagePerHit() <= 0 ? REFERENCE_DAMAGE : blast.profile.damagePerHit();
        return .3f * (float) Math.sqrt(Math.clamp(damage / REFERENCE_DAMAGE, .4, 8));
    }

    /** The clock of a blast's recorded fire: a smaller one burns faster. A fuel-air round's begins when its mist lights. */
    private static float fireClock(Blast blast) {
        return (blast.seconds - (blast.style == Style.FUEL_AIR ? FUEL_AIR_IGNITION_SECONDS : 0)) / (float) Math.sqrt(fire(blast));
    }

    /**
     * How large a shell's burst is beside the recorded one, a 20-damage shell's of some 25 m: the earth it lifts grows with
     * its charge, so its height with the root of it, a Cruise Missile/120's to twice as much.
     */
    static float shellScale(@Nullable ResolvedAttack.Shot profile) {
        double damage = profile == null || profile.damagePerHit() <= 0 ? REFERENCE_DAMAGE : profile.damagePerHit();
        return 1.2f * (float) Math.pow(Math.clamp(damage / REFERENCE_DAMAGE, .25, 8), .45);
    }

    /** How much longer the charge of a burst of this size ({@link #shellScale}) flashes than a small shell's: a Cruise Missile's is a ball of fire. */
    static float burning(float size) { return Math.max(1, (size / 1.35f) * (size / 1.35f)); }

    /**
     * The clock of a shell's recorded burst: a larger one takes longer, and the jets shoot up faster than they were recorded.
     * Its first frame, which also brings the mark on the ground, already shows the burst over it.
     */
    private static float shellClock(Blast blast) {
        float t = .05f + blast.seconds / (float) Math.sqrt(shellScale(blast.profile));
        return t + .45f * (1 - (float) Math.exp(-t / .35f));
    }

    /** Use the landing's own clock and damage, including dropped bombs and strikes without a firing unit. */
    ImpactShake shake(BoardProjectionCamera camera) {
        var shake = ImpactShake.NONE;
        for (Blast blast : blasts) {
            if (blast.style == Style.DUD || blast.style == Style.MINES || blast.style == Style.STAR_SHELL) { continue; }
            float age = blast.seconds - (blast.style == Style.FUEL_AIR ? FUEL_AIR_IGNITION_SECONDS : 0);
            float damage = blast.nuke != null ? blast.nuke.baseDamage
                  : blast.profile == null ? 0 : (float) blast.profile.damagePerHit();
            shake = shake.stronger(camera, blast.ground, damage, age, blast.drawSeed);
        }
        return shake;
    }

    /**
     * Hands each nuclear blast's scorch to the terrain once, as it goes off: its blast area is the round's Base Damage
     * over its Degradation in hexes, where the damage reaches nothing, and its crater twice its Crater Depth (the rules'
     * one level less every two hexes).
     */
    void scorches(Consumer<GpuGroundDamage.Scorch> receiver, BoardAtmosphere.Settings sky) {
        for (Blast blast : blasts) {
            if (!nuclear(blast) || blast.scorched || blast.seconds < 0) { continue; }
            blast.scorched = true;
            receiver.accept(scorch(blast.ground.cpy(), blast.nuke, sky.effects().windVector(new Vector3())));
        }
    }

    /** The scorch a scheduled strike leaves as it goes off; none by a conventional explosion. */
    static GpuGroundDamage.Scorch scorch(megamek.common.NuclearDetonation strike) {
        return strike.kind() == megamek.common.NuclearDetonation.Kind.EXPLOSION ? null
              : scorch(BoardGeometry.center(strike.coords(), strike.elevation()), strike.stats(), Vector3.Zero);
    }

    private static GpuGroundDamage.Scorch scorch(Vector3 ground, NukeStats nuke, Vector3 wind) {
        return new GpuGroundDamage.Scorch(ground, nuclearRadius(nuke), 2 * nuke.craterDepth * BoardGeometry.height(), wind);
    }

    /**
     * A nuclear blast's flash on the whole view (GpuAtmosphere.setFlash): {@code intensity} in display-linear light,
     * {@code warmth} from the white-hot instant (0) to the orange fireball (1), centred on the fireball.
     */
    record Flash(float intensity, float warmth, Vector3 centre) {
        static final Flash NONE = new Flash(0, 0, Vector3.Zero);
    }

    /**
     * The brightest nuclear flash now (#pulse): most of it gone in a second as the fireball takes over, a warm
     * afterglow fading over the next few. It whites out the view from the strike's very first frame, the one that also
     * brings the changed ground (UnitPlayback#advance): nothing of the result is to be seen before it.
     */
    Flash flash() {
        Flash brightest = Flash.NONE;
        for (Blast blast : blasts) {
            float seconds = blast.seconds;
            if (!nuclear(blast) || seconds > 6) { continue; }
            float intensity = 5 * pulse(seconds) + .35f * (float) Math.exp(-seconds / .7f);
            if (intensity > brightest.intensity()) {
                float radius = nuclearRadius(blast.nuke);
                brightest = new Flash(intensity, Math.clamp(seconds / 1.2f, 0, 1),
                      blast.ground.cpy().add(0, 0, radius * .1f));
            }
        }
        return brightest;
    }

    /**
     * The blast seconds a shock front takes to cross a blast area of {@code radius} world units: {@link #SHOCK_SECONDS}
     * from {@link #SHOCK_HEXES} hexes, less for a smaller blast, at least half of it.
     */
    static float shockSeconds(float radius) {
        return SHOCK_SECONDS * Math.clamp((float) Math.sqrt(radius / BoardGeometry.height() / SHOCK_HEXES), .5f, 1);
    }

    /**
     * How far a nuclear shock front has spread after {@code seconds} of its blast: it slows as it spreads, to half its
     * first speed at the edge of the area, which it reaches at {@link #shockSeconds}. Never slower: what it brings down
     * goes like a wave, without a pause between the last buildings.
     */
    static float shockReach(float seconds, float radius) {
        return radius * ((float) Math.sqrt(1 + 3 * Math.clamp(seconds / shockSeconds(radius), 0, 1)) - 1);
    }

    /** The blast seconds at which the front reaches {@code distance} from Ground Zero: {@link #shockReach} inverted. */
    static float shockArrival(float distance, float radius) {
        float share = Math.clamp(distance / radius, 0, 1);
        return shockSeconds(radius) * share * (2 + share) / 3;
    }

    /** The blast seconds the front takes per world unit at {@code distance} from Ground Zero: {@link #shockArrival}'s slope. */
    static float shockSlowness(float distance, float radius) {
        return shockSeconds(radius) * 2 * (1 + Math.clamp(distance / radius, 0, 1)) / (3 * radius);
    }

    /**
     * The live nuclear blasts' shock fronts, newest first, at most {@link #MAX_SHOCKS}, as terrain-shocks.glsl reads them:
     * ground zero's x and y, the blast area's radius in world units and the front's clock: the blast's seconds, scaled
     * so that every front crosses its area in {@link #SHOCK_SECONDS}. Returns how many.
     */
    int shocks(float[] out) {
        int count = 0;
        // The nuclear fronts first, which also spread their scorch; a conventional explosion's moves the plants alone, its
        // radius negative (terrain-shocks.glsl).
        for (boolean explosions : new boolean[] { false, true }) {
            for (int index = blasts.size() - 1; index >= 0 && count < MAX_SHOCKS; index--) {
                Blast blast = blasts.get(index);
                if (blast.nuke == null || blast.seconds < 0 || nuclear(blast) == explosions) { continue; }
                float radius = nuclearRadius(blast.nuke);
                out[count * 4] = blast.ground.x;
                out[count * 4 + 1] = blast.ground.y;
                out[count * 4 + 2] = explosions ? -radius : radius;
                out[count * 4 + 3] = blast.seconds * SHOCK_SECONDS / shockSeconds(radius);
                count++;
            }
        }
        return count;
    }

    /** A nuclear strike's or an orbital bombardment's blast, or a round's nuclear one; not a conventional explosion's. */
    private static boolean nuclear(Blast blast) {
        return blast.nuke != null && blast.kind != megamek.common.NuclearDetonation.Kind.EXPLOSION;
    }

    /** A nuclear blast area's radius in world units: where its damage, falling by the Degradation per hex, ends. */
    static float nuclearRadius(NukeStats nuke) {
        return (float) nuke.baseDamage / Math.max(1, nuke.degradation) * BoardGeometry.height();
    }

    int size() { return blasts.size() + wrecks.size(); }

    /** Whether a nuclear blast is live. */
    boolean nuclear() { return blasts.stream().anyMatch(GpuArtilleryBlast::nuclear); }

    void clear() {
        blasts.clear();
        wrecks.clear();
    }

    /**
     * The clouds of the live blasts. A shell's is one burst of earth, a cluster round's one carpet of dust. A nuclear blast has
     * the dust wall behind its front and the cloud over ground zero, white over water. Thin air lifts less dust, and so does ground wet with rain or under falling snow. Without air there is no
     * front and nothing billows: the soil flies up and falls back on its own arcs, the slower the lighter the world.
     */
    List<Cloud> clouds(BoardScene scene, BoardAtmosphere.Settings sky) {
        boolean air = sky.pressure().isDenserThan(Atmosphere.TRACE);
        float lifted = lifted(sky);
        var clouds = new ArrayList<Cloud>();
        for (Wreck wreck : wrecks) {
            float late = Math.clamp((wreck.seconds / wreck.lasts - .25f) / .75f, 0, 1), left = (float) Math.exp(-.95 * wreck.lasts * late) * fadeOut(late, .6f);
            // Without air the fire goes out at once and leaves no smoke.
            if (!air) { left = 1 - Math.clamp(wreck.clock() / .6f, 0, 1); }
            float scale = BoardRelief.metres(wreck.size);
            clouds.add(new Cloud(Flow.WRECK, wreck.hull.cpy().add(0, 0, -WRECK_HULL * scale), wreck.clock(), scale, wreck.seed, left, GpuBlastClouds.MIST.cpy().lerp(GpuBlastClouds.SOOT, .72f), 1, 1 + .5f * (float) Math.exp(-8 * wreck.clock()), .3f, late));
        }
        for (Blast blast : blasts) {
            // A strike's very first frame is all flash.
            if (nuclear(blast) && blast.seconds <= 0) { continue; }
            float metre = BoardRelief.metres(1);
            if (blast.nuke == null && (blast.style == Style.SHELL || scatters(blast.style))) {
                clouds.add(burst(blast, scene, air, sky.gravity(), lifted, metre));
                // The largest charges, a Cruise Missile's, sweep the dust off the ground as far as they reach.
                if (air && blast.style == Style.SHELL && blast.area.hexRadius() >= RING_HEXES) { clouds.add(ring(blast, (blast.area.hexRadius() + .5f) * BoardGeometry.height(), .5f * lifted, 7)); }
            }
            if (fire(blast) > 0) { burn(blast, scene, air, sky.gravity(), lifted, metre, clouds); }
            if (!nuclear(blast)) { continue; }
            float radius = nuclearRadius(blast.nuke);
            float scale = cloudScale(radius / metre);
            // In its second half the dust spreads, sinks and thins, always by the same share, or a thick cloud would go all
            // at once. The mushroom does so two seconds later.
            float gone = Math.clamp(2 * blast.seconds / NUCLEAR_SECONDS - 1, 0, 1), late = Math.clamp((blast.seconds - 11) / (NUCLEAR_SECONDS - 11), 0, 1);
            float left = (float) Math.exp(-4.2 * Math.pow(late, 1.3)) * fadeOut(late, .8f);
            float fade = (float) Math.exp(-2.5 * gone) * fadeOut(gone, .7f);
            float wall = Math.min(scale, radius / metre / RECORDED_AREA);
            // The recorded front runs with this blast's own (#shockReach) until it leaves the recording, then on in real time.
            float edge = RECORDED_AREA * wall * metre, reach = Math.min(1, shockReach(blast.seconds, radius) / edge);
            float clock = reach < 1 ? shockSeconds(RECORDED_AREA * metre) * reach * (2 + reach) / 3
                  : shockSeconds(RECORDED_AREA * metre) + blast.seconds - shockArrival(edge, radius);
            var tile = BoardGeometry.tile(scene, blast.ground.x, blast.ground.y);
            boolean water = tile != null && tile.waterDepth() > 0;
            float own = blast.seconds / (float) Math.sqrt(scale);
            if (Float.isNaN(blast.crater)) {
                int deep = blast.nuke.craterDepth;
                blast.crater = tile == null ? 0 : Math.clamp(GpuBlastClouds.around(scene, tile.coords(), 4 * deep + 1) * BoardGeometry.level() - blast.ground.z, 0, deep * BoardGeometry.level());
            }
            var foot = blast.ground.cpy().add(0, 0, blast.crater);
            if (!air) {
                clouds.add(new Cloud(Flow.CURTAIN, foot, own * (float) Math.sqrt(Math.max(.02f, sky.gravity())),
                      scale * metre, tile == null ? blast.drawSeed : tile.coords().hashCode(), fadeOut(gone, .5f), GpuBlastClouds.VAPOUR, 1, 1, 0, 0));
                continue;
            }
            // A front many times the recorded one stays a low sheet.
            clouds.add(new Cloud(Flow.FRONT, blast.ground, clock, wall * metre, blast.drawSeed, fade * lifted, GpuBlastClouds.VAPOUR, Math.clamp(1.8f / wall, .4f, 1), 0, 0, gone));
            // The mushroom rises ever slower and so keeps its cap and stem; as its fire goes out it pales, and the dirt falls out of it.
            float risen = own < 7 ? own : 7 + (own - 7) * .5f, pale = Math.clamp((own - 4.5f) / 4.5f, 0, 1);
            var smoke = water ? GpuBlastClouds.SPRAY : (blast.kind == NuclearDetonation.Kind.ORBITAL ? GpuBlastClouds.EARTH : GpuBlastClouds.VAPOUR).cpy().lerp(GpuBlastClouds.PALE, pale);
            // A warhead of kilotons is more than a larger copy: its cloud stands taller and burns longer, and what falls back
            // out of its stem rolls out from the foot as a second skirt of dust.
            float big = Math.clamp((float) Math.log(radius / metre / RECORDED_AREA) / 2.1f, 0, 1);
            float surge = own - 1.8f;
            if (big > .1f && surge > 0) {
                clouds.add(new Cloud(Flow.FRONT, blast.ground, surge * .55f, .4f * scale * metre, blast.drawSeed + 1,
                      .6f * Math.min(1, 4 * big) * fade * lifted, GpuBlastClouds.VAPOUR, 1, 1, water ? 0 : .5f, gone));
            }
            clouds.add(new Cloud(Flow.NUCLEAR, foot, risen, scale * metre * (1 + .2f * late), blast.drawSeed, left, smoke,
                  (1 + .3f * big) * (1 - .35f * late), (1 + .35f * big) * (1 - .45f * pale), water ? 0 : .5f - .2f * pale, late));
        }
        return clouds;
    }

    /** How much dust there is to lift, beside dry ground in a full atmosphere: none without air. */
    static float lifted(BoardAtmosphere.Settings sky) {
        return !sky.pressure().isDenserThan(Atmosphere.TRACE) ? 0 : (sky.pressure().isThin() ? .55f : 1) * (1 - .6f * Math.max(sky.effects().rain(), sky.effects().snow()));
    }

    /** Whether a blast kicks up its dust in several small places, or a single one, instead of one large burst. */
    private static boolean scatters(Style style) { return style == Style.CLUSTER || style == Style.MINES || style == Style.DUD; }

    /**
     * What a shell throws up, in a vacuum the earth alone on its arcs, or the carpet of a cluster round's bomblets. Mines settle with a
     * little dust each, and a round that did not go off throws up one small burst of dirt; neither has a flash.
     */
    private static Cloud burst(Blast blast, BoardScene scene, boolean air, float gravity, float lifted, float metre) {
        boolean cluster = scatters(blast.style);
        float scale = cluster ? 1 : shellScale(blast.profile), clock = cluster ? blast.seconds : shellClock(blast);
        float late = Math.clamp((clock - 4) / ((cluster ? life(blast) : SHELL_SECONDS) - 4), 0, 1), left = (float) Math.exp(-1.5 * late) * fadeOut(late, .5f);
        var tile = BoardGeometry.tile(scene, blast.ground.x, blast.ground.y);
        // Fresh earth is darker than the dust that stays of it; spray is not.
        float dark = tile != null && tile.waterDepth() > 0 ? 0 : cluster ? .8f - .3f * Math.min(1, clock / 3) : .92f - .4f * Math.clamp((clock - 1) / 3.5f, 0, 1);
        if (cluster) {
            if (blast.style == Style.DUD) { return new Cloud(Flow.CARPET, blast.ground, clock, metre, blast.drawSeed, left * lifted, GpuBlastClouds.VAPOUR, 1, 0, dark, late, new float[] { 0, 0, 1.3f, 0 }); }
            boolean mines = blast.style == Style.MINES;
            var bomblets = new float[4 * blast.pieces.size()];
            for (int i = 0; i < blast.pieces.size(); i++) {
                var landing = blast.landings.get(i);
                bomblets[4 * i] = (landing.x - blast.ground.x) / metre;
                bomblets[4 * i + 1] = (landing.y - blast.ground.y) / metre;
                bomblets[4 * i + 2] = (mines ? .3f : .75f) + (mines ? .1f : .55f) * random(blast.drawSeed, i + 480);
                bomblets[4 * i + 3] = blast.pieces.get(i).landing();
            }
            return new Cloud(Flow.CARPET, blast.ground, clock, metre, blast.drawSeed, left * lifted, GpuBlastClouds.VAPOUR, 1, mines ? 0 : 1, dark, late, bomblets);
        }
        if (!air) {
            float size = SHELL_CURTAIN * scale;
            return new Cloud(Flow.CURTAIN, blast.ground, blast.seconds * (float) Math.sqrt(Math.max(.02f, gravity) / size), size * metre, blast.drawSeed,
                  fadeOut(clock / SHELL_SECONDS, .5f), GpuBlastClouds.VAPOUR, 1, 1, dark, 0);
        }
        return new Cloud(Flow.SHELL, blast.ground, clock, scale * metre, blast.drawSeed, left * lifted, GpuBlastClouds.VAPOUR, .5f + .5f * (float) Math.sqrt(burning(scale)), 1, dark, late);
    }

    /**
     * Fuel that burns in the open: a pale mist first where a fuel-air round spreads it, then all of it at once, rolling up into
     * black smoke. An explosion that brought structures down has a faint ring of dust behind its front besides (user,
     * 2026-11-09: it stirs the ground, it does not lift it). Without air there is only what it throws.
     */
    private static void burn(Blast blast, BoardScene scene, boolean air, float gravity, float lifted, float metre, List<Cloud> clouds) {
        if (!air) {
            clouds.add(burst(blast, scene, false, gravity, lifted, metre));
            return;
        }
        // However large the fire was, the ground shows through its smoke after some six seconds.
        float scale = fire(blast), clock = fireClock(blast), late = Math.clamp((blast.seconds - 3.5f) / (FIRE_SECONDS - 3.5f), 0, 1), left = (float) Math.exp(-4 * late) * fadeOut(late, .6f);
        float spread = Math.clamp(blast.seconds / FUEL_AIR_IGNITION_SECONDS, 0, 1), lit = Math.clamp(clock / .07f, 0, 1);
        boolean mist = blast.style == Style.FUEL_AIR;
        // Fuel flares up, then burns yellow, not white. The recording begins small and all aflame and has its darker folds only later: its first
        // half second is over in a few frames.
        float hot = .59f + .5f * (float) Math.exp(-Math.max(0, clock) / .2f) + .42f * Math.clamp((clock - 1.2f) / 3.3f, 0, 1);
        // A wide sheet of fire draws together instead of standing as tall as it is broad.
        clouds.add(new Cloud(Flow.FUEL, blast.ground, Math.max(0, clock) + .45f * Math.clamp(clock / .08f, 0, 1), scale * metre * (mist && clock < 0 ? .2f + .8f * spread * (2 - spread) : 1), blast.drawSeed,
              left * (mist ? .45f + .55f * lit : 1), mist ? GpuBlastClouds.MIST.cpy().lerp(GpuBlastClouds.SOOT, lit) : GpuBlastClouds.SOOT, Math.clamp(1.25f / scale, .5f, 1), mist ? hot * lit : hot, .3f, late));
        if (blast.nuke != null) { clouds.add(ring(blast, nuclearRadius(blast.nuke), .3f * lifted, 3)); }
    }

    /** The low dust behind a front that is not a strike's, over its whole area; it is gone {@code seconds} after the front got there. */
    private static Cloud ring(Blast blast, float radius, float opacity, float seconds) {
        float metre = BoardRelief.metres(1), reach = Math.min(1, shockReach(blast.seconds, radius) / radius);
        float after = reach < 1 ? 0 : blast.seconds - shockSeconds(radius), gone = Math.clamp(after / seconds, 0, 1);
        return new Cloud(Flow.FRONT, blast.ground, shockSeconds(RECORDED_AREA * metre) * reach * (2 + reach) / 3 + after, radius / RECORDED_AREA, blast.drawSeed,
              opacity * fadeOut(gone, .2f), GpuBlastClouds.VAPOUR, 1, 1, 0, gone);
    }

    /** How much of a live blast's cloud in this hex has turned into the dust it leaves behind; all of it where none is live. */
    float settled(Coords hex) {
        var centre = BoardGeometry.center(hex, 0);
        float least = 1;
        for (Blast blast : blasts) {
            if (Math.hypot(blast.ground.x - centre.x, blast.ground.y - centre.y) > BoardGeometry.height() * .3f) { continue; }
            least = Math.min(least, 1 - fadeOut(blast.seconds / life(blast) / .92f, .5f));
        }
        return least;
    }

    /**
     * The light the live nuclear fireballs throw on the board: white and over the whole blast area in the first moments,
     * then orange and dying down as the fireball climbs and its smoke closes over it. A shell's and its bomblets' flashes are
     * over in a moment.
     */
    void lights(List<GpuLavaLighting.Source> into) {
        for (Wreck wreck : wrecks) {
            float t = wreck.clock(), power = 1.1f * Math.min(1, .3f + 6 * t) * (float) Math.exp(-t / .8f);
            if (power > .02f) {
                into.add(new GpuLavaLighting.Source(-1, wreck.hull.cpy().add(0, 0, BoardRelief.metres(wreck.size * 6 * t)), power,
                      FIRELIGHT.cpy().lerp(EMBERLIGHT, Math.min(1, t / 2)), BoardRelief.metres(42 * (float) Math.sqrt(wreck.size))));
            }
        }
        for (Blast blast : blasts) {
            if (blast.seconds > 9) { continue; }
            if (blast.nuke == null && blast.style == Style.SHELL) {
                float size = shellScale(blast.profile), burning = burning(size);
                float power = 1.8f / (float) Math.sqrt(burning) * flash(shellClock(blast) / burning);
                if (power > .02f) { into.add(new GpuLavaLighting.Source(-1, blast.ground.cpy().add(0, 0, BoardRelief.metres(4 * size)), power, FLASH, BoardRelief.metres(49 * (float) Math.sqrt(size)))); }
            }
            // Each bomblet lights the few metres about it, never the whole hex; every second one is enough of them.
            if (blast.style == Style.CLUSTER) {
                for (int i = 0; i < blast.pieces.size(); i += 2) {
                    float power = .28f * flash(blast.seconds - blast.pieces.get(i).landing());
                    if (power > .02f) { into.add(new GpuLavaLighting.Source(-1, blast.landings.get(i).cpy().add(0, 0, BoardRelief.metres(1.5f)), power, FLASH, BoardRelief.metres(9))); }
                }
            }
            if (fire(blast) > 0 && fireClock(blast) > 0) {
                float size = fire(blast), t = fireClock(blast), cool = Math.clamp(t / 4, 0, 1);
                into.add(new GpuLavaLighting.Source(-1, blast.ground.cpy().add(0, 0, BoardRelief.metres(size * (18 + 14 * t))), .8f * Math.min(1, .2f + 1.6f * t) * (float) Math.exp(-t / 2.2f),
                      FIRELIGHT.cpy().lerp(EMBERLIGHT, cool), BoardRelief.metres(110 * (float) Math.sqrt(size))));
            }
            if (!nuclear(blast)) { continue; }
            float scale = cloudScale(nuclearRadius(blast.nuke) / BoardRelief.metres(1));
            float t = blast.seconds / (float) Math.sqrt(scale);
            float power = 14 * pulse(t) + 6 * (float) Math.exp(-t / 2.6f);
            float cool = Math.clamp(t / 3.5f, 0, 1);
            var centre = blast.ground.cpy().add(0, 0, (Float.isNaN(blast.crater) ? 0 : blast.crater) + BoardRelief.metres(scale * (28 + 24 * t)));
            into.add(new GpuLavaLighting.Source(-1, centre, power, new Vector3(1.5f, 1.35f - .75f * cool, 1.15f - 1.02f * cool),
                  BoardRelief.metres(scale * (430 - 190 * cool))));
        }
    }

    /** The light of a charge that goes off is nearly white, that of burning fuel warm: any yellower, and grass looks painted. */
    private static final Vector3 FLASH = new Vector3(1.2f, 1, 1.15f), FIRELIGHT = new Vector3(1.2f, .74f, .85f), EMBERLIGHT = new Vector3(1.05f, .5f, .35f);

    /** How bright a charge still burns {@code t} seconds after it went off. */
    private static float flash(float t) { return t < 0 ? 0 : 1 - Math.clamp((t - .05f) / .17f, 0, 1); }

    /**
     * The two pulses of a nuclear flash: a first glint, dimmed for a moment by the shock front's own glow, then the longer
     * second one. The view stays white between them.
     */
    static float pulse(float t) {
        float first = (float) Math.exp(-Math.pow(Math.max(0, t - .05) / .025, 2));
        float second = t < .05f ? 0 : (1 - (float) Math.exp(-(t - .05f) / .04f)) * (float) Math.exp(-(t - .05f) / .12f);
        return Math.max(first, second);
    }

    /** What a shell throws up without air beside what the recorded strike does. */
    private static final float SHELL_CURTAIN = .07f;
    /** The recorded strike's blast area in metres: half a kiloton's twenty hexes. */
    static final float RECORDED_AREA = 600;

    /**
     * How large a strike's cloud is beside the recorded one. A true cloud grows with the blast area; on a board of a
     * kilometre a large one would stand far out of the picture, so the scale is pressed.
     */
    static float cloudScale(float area) { return Math.clamp(1.15f * (float) Math.pow(area / RECORDED_AREA, .28), .75f, 2.1f); }

    /** Queues the volumes of every live blast. */
    void emit(GpuExplosionEffects explosions) {
        for (Blast blast : blasts) {
            explosions.source(blast, blast.seconds);
            if (blast.nuke != null && !nuclear(blast)) { continue; }
            if (blast.nuke != null) {
                nuclear(explosions, blast.ground, nuclearRadius(blast.nuke), blast.seconds, blast.drawSeed,
                      blast.kind == megamek.common.NuclearDetonation.Kind.ORBITAL);
                continue;
            }
            var scatter = new Scatter(blast.pieces, blast.landings, blast.heading, blast.opening, blast.intensity);
            emit(explosions, blast.ground, blast.size, scatter, blast.style, blast.seconds, blast.drawSeed);
        }
    }

    /**
     * What a blast throws or drops, and where it all lands.
     *
     * @param pieces   the fragments, bomblets or mines
     * @param landings where each piece lands
     * @param heading  the shell's direction of travel across the ground, a unit vector
     */
    private record Scatter(List<Piece> pieces, List<Vector3> landings, Vector3 heading, @Nullable Vector3 opening,
          float intensity) { }

    /** The direction from {@code from} to {@code to} across the ground, or the default heading if they coincide. */
    private static Vector3 heading(Vector3 from, Vector3 to) {
        var heading = new Vector3(to.x - from.x, to.y - from.y, 0);
        return heading.isZero(.001f) ? DEFAULT_HEADING : heading.nor();
    }

    /**
     * Queues the volumes of one blast {@code seconds} after contact, on level ground centred on its target hex. The
     * result depends only on its arguments, so the shader preview and the review sheets can show any moment of any
     * blast. A {@link Style#CLUSTER} blast shows a Long Tom's cluster round ({@link #PREVIEW_CLUSTER}).
     */
    void emit(GpuExplosionEffects explosions, Vector3 ground, float size, int hexRadius, Style style, float seconds,
          int seed) {
        List<Piece> pieces = switch (style) {
            case MINES -> mines(seed, minesFor(PREVIEW_MINE_DENSITY));
            case CLUSTER -> bomblets(PREVIEW_CLUSTER, seed);
            case DUD, STAR_SHELL -> List.of();
            case FUEL_AIR -> fuelAirHexes(null, hexRadius);
            default -> debrisPieces(null, hexRadius, seed);
        };
        List<Vector3> landings = new ArrayList<>(pieces.size());
        for (Piece piece : pieces) {
            landings.add(new Vector3(ground.x + piece.offsetX(), ground.y + piece.offsetY(), ground.z));
        }
        emit(explosions, ground, size, new Scatter(pieces, landings, DEFAULT_HEADING, null, 1), style, seconds, seed);
    }

    private void emit(GpuExplosionEffects explosions, Vector3 ground, float size, Scatter scatter, Style style,
          float seconds, int seed) {
        if (style == Style.NUCLEAR) {
            nuclear(explosions, ground, nuclearRadius(AreaEffectHelper.getNukeStats(DAVY_CROCKETT_TYPE)), seconds, seed, false);
            return;
        }
        if (seconds < 0 || seconds >= SECONDS) { return; }
        if (style == Style.MINES) {
            minefield(explosions, ground, scatter, seconds, seed);
            return;
        }
        if (style == Style.CLUSTER) {
            cluster(explosions, ground, scatter, seconds, seed);
            return;
        }
        if (style == Style.STAR_SHELL) {
            starShell(explosions, burstPoint(ground, scatter.opening()), seconds, seed);
            return;
        }
        // A fuel-air round and one that did not go off are clouds alone (clouds).
        if (style != Style.FUEL_AIR && style != Style.DUD) { debris(explosions, ground, size, scatter.pieces(), scatter.landings(), seconds, seed); }
    }

    /** Where an illumination round bursts: where its flight ended in the air, else straight over its target. */
    private static Vector3 burstPoint(Vector3 ground, @Nullable Vector3 opening) {
        return opening != null ? opening : new Vector3(ground).add(0, 0, BoardGeometry.height() * GpuStarShells.HANG_HEXES);
    }

    /**
     * Where each illumination round still bursting opened, by its target hex: the flare it hangs starts there and
     * glides to its place over its hex.
     */
    Map<Coords, Vector3> starShellOpenings() {
        Map<Coords, Vector3> openings = new HashMap<>();
        for (Blast blast : blasts) {
            if ((blast.style == Style.STAR_SHELL) && (blast.targetHex != null)) {
                openings.put(blast.targetHex, burstPoint(blast.ground, blast.opening));
            }
        }
        return openings;
    }

    /**
     * An illumination round bursting: a small sharp pop high over its target as the charge throws its flare out, and a
     * pale puff that drifts off. The flare itself hangs from GpuStarShells, for as long as the rules have it burn.
     */
    private void starShell(GpuExplosionEffects explosions, Vector3 burst, float seconds, int seed) {
        float hex = BoardGeometry.height();
        float flashAge = seconds / .25f;
        if (flashAge < 1) {
            explosions.add(burst, hex * (.06f + .08f * flashAge), flashAge, 1, fadeOut(flashAge, .3f), seed + 1,
                  BRIGHT_FIRE, Vector3.Zero);
        }
        float puffSeconds = seconds - .05f;
        float puffAge = puffSeconds / 1.6f;
        if (puffAge >= 0 && puffAge < 1) {
            float swell = 1 - (float) Math.exp(-puffSeconds * 2.5f);
            point.set(burst).add(0, 0, hex * .1f * swell);
            explosions.downwind(point, puffSeconds);
            explosions.add(point, hex * (.06f + .14f * swell), puffAge, 0, .4f * fadeOut(puffAge, .2f), seed + 2,
                  PALE_SMOKE, Vector3.Zero);
        }
    }

    /**
     * One piece for every hex a fuel-air round covers, the target hex and each ring out to {@code hexRadius}, at the
     * hex's centre. Each lights at ignition and leaves its hex burnt.
     *
     * @param target the target hex, or {@code null} for a blast drawn without an attack, laid out around a fixed hex
     */
    static List<Piece> fuelAirHexes(@Nullable Coords target, int hexRadius) {
        Coords centre = target == null ? PREVIEW_HEX : target;
        Vector3 origin = BoardGeometry.center(centre, 0);
        List<Piece> pieces = new ArrayList<>();
        for (int ring = 0; ring <= hexRadius; ring++) {
            for (Coords hex : ring == 0 ? List.of(centre) : centre.allAtDistance(ring)) {
                Vector3 hexCentre = BoardGeometry.center(hex, 0);
                pieces.add(new Piece(hexCentre.x - origin.x, hexCentre.y - origin.y, ring, 0,
                      FUEL_AIR_CHAR_SECONDS + pieces.size() * FUEL_AIR_CHAR_STEP, true));
            }
        }
        return pieces;
    }

    /**
     * A minefield round: no blast, only the small charge that pushes the mines out of the back of the shell in the
     * air above the hex, a brief pop and a thin puff that clears within a second. The mines leave one after another
     * as the shell carries on, a short stream along its line of flight, then fan out and drift down into that hex
     * alone, each settling with a small puff of dust and lying there as a small dark shape until the blast is over.
     * The minefield marker shows the field after that, to the players who know of it.
     */
    private void minefield(GpuExplosionEffects explosions, Vector3 ground, Scatter scatter, float seconds, int seed) {
        float hex = BoardGeometry.height();
        Vector3 heading = scatter.heading();
        if (scatter.opening() != null) {
            // The round's flight ended where it came down to the dispenser's height: it opens right there.
            burst.set(scatter.opening());
        } else {
            // The shell opens a little short of the hex's centre, so its stream of mines passes over the middle.
            burst.set(ground).mulAdd(heading, -hex * DISPENSER_LEAD).add(0, 0, hex * DISPENSER_HEXES);
        }
        float popAge = seconds / .15f;
        if (popAge < 1) {
            explosions.add(burst, hex * (.07f + .05f * popAge), popAge, .3f, .8f * fadeOut(popAge, .3f), seed + 1,
                  PALE_SMOKE, Vector3.Zero);
        }
        float puffSeconds = seconds - .03f;
        float puffAge = puffSeconds / 1.2f;
        if (puffAge >= 0 && puffAge < 1) {
            float swell = 1 - (float) Math.exp(-puffSeconds * 3);
            point.set(burst).mulAdd(heading, hex * .1f * swell);
            explosions.downwind(point, puffSeconds);
            explosions.add(point, hex * (.07f + .12f * swell), puffAge, 0, .3f * fadeOut(puffAge, .1f), seed + 2,
                  PALE_SMOKE, Vector3.Zero);
        }
        List<Piece> pieces = scatter.pieces();
        for (int index = 0; index < pieces.size(); index++) {
            Piece piece = pieces.get(index);
            Vector3 landing = scatter.landings().get(index);
            float mineSize = hex * MINE_SIZE;
            float travel = (seconds - piece.launch()) / piece.flight();
            if (travel > 0 && travel < 1) {
                // Each mine leaves where the shell has got to by its release, so together they form a stream along
                // the line of flight; then it falls, slowing as it nears the ground, pushed a little downwind.
                point.set(burst).mulAdd(heading, hex * DISPENSER_SPEED * piece.launch());
                float eased = 1 - (1 - travel) * (1 - travel);
                point.lerp(landing, eased);
                explosions.downwind(point, .25f * travel * (1 - travel));
                explosions.add(point, mineSize, .5f, 0, 1, seed + index * 41, MINE, Vector3.Zero);
            } else if (travel >= 1) {
                point.set(landing).add(0, 0, mineSize * .6f);
                explosions.add(point, mineSize, .5f, 0, 1, seed + index * 41, MINE, Vector3.Zero);
            }
        }
    }

    /**
     * A cluster round in the air: its casing opens above the target with a small flash and a dark puff, and its bomblets
     * fall as short streaks across the target hex and the ring around it. What each lifts there is part of one carpet
     * ({@link #burst}).
     */
    private void cluster(GpuExplosionEffects explosions, Vector3 ground, Scatter scatter, float seconds, int seed) {
        float hex = BoardGeometry.height();
        List<Piece> pieces = scatter.pieces();
        List<Vector3> landings = scatter.landings();
        // Where the round's flight ended at the burst height, else straight above its target.
        if (scatter.opening() != null) {
            burst.set(scatter.opening());
        } else {
            burst.set(ground).add(0, 0, hex * AIR_BURST_HEXES);
        }
        float flashAge = seconds / .14f;
        if (flashAge < 1) {
            explosions.add(burst, hex * (.05f + .07f * flashAge), flashAge, 1, fadeOut(flashAge, .3f), seed + 1, BRIGHT_FIRE, Vector3.Zero);
        }
        // The charge that opens the casing is small: its smoke swells fast, thins, and the wind carries it off.
        float smokeSeconds = seconds - .05f, casingSmokeAge = smokeSeconds / 1.6f;
        if (casingSmokeAge >= 0 && casingSmokeAge < 1) {
            float swell = 1 - (float) Math.exp(-smokeSeconds * 3);
            point.set(burst);
            explosions.downwind(point, smokeSeconds);
            explosions.add(point, hex * (.05f + .17f * swell), casingSmokeAge, 0, .38f * fadeOut(casingSmokeAge, .1f), seed + 2, SMOKE, Vector3.Zero);
        }
        for (int index = 0; index < pieces.size(); index++) {
            Piece piece = pieces.get(index);
            Vector3 landing = landings.get(index);
            float travel = (seconds - piece.launch()) / piece.flight();
            if (travel > 0 && travel < 1) {
                // Slow out of the casing, fast into the ground.
                point.set(burst).lerp(landing, travel * travel);
                axis.set(landing).sub(burst).nor().scl(2.2f);
                explosions.add(point, hex * .013f, .5f, 0, .9f, seed + index * 41, DEBRIS, axis);
            }
        }
    }

    /**
     * A nuclear blast, every size of it scaled to its blast area's {@code radius}: a blinding fireball that swells and
     * rises into the mushroom (clouds), the shock front racing out over
     * the whole blast area in its first seconds with a ring of thrown dust, a condensation ring hanging around the stem
     * as the front passes, and the base surge rolling out beneath. The fireball lights the ground as it burns
     * (GpuExplosionEffects.lights).
     */
    private void nuclear(GpuExplosionEffects explosions, Vector3 ground, float radius, float seconds, int seed,
          boolean orbital) {
        if (seconds < 0 || seconds >= NUCLEAR_SECONDS) { return; }
        float lance = seconds / .15f;
        if (orbital && lance < 1) {
            // An orbital bombardment comes down from the sky as a lance of fire, gone into its fireball at once.
            for (int puff = 0; puff < 6; puff++) {
                point.set(ground).add(0, 0, radius * (.08f + .22f * puff) * (1 - lance * .8f));
                explosions.add(point, radius * (.05f - .005f * puff), lance, 1, fadeOut(lance, .4f), seed + 61 + puff,
                      BRIGHT_FIRE, Vector3.Zero);
            }
        }
    }

    /**
     * Shell fragments: too fast to follow, so in flight each is only a faint streak on a nearly straight line, and
     * they strike the damaged hexes as a quick ripple outward, inner ring first, within about a third of a second.
     * Where one strikes, it kicks a small puff of dust off the ground, the fragment that marks its hex a larger one.
     */
    private void debris(GpuExplosionEffects explosions, Vector3 ground, float size, List<Piece> pieces,
          List<Vector3> landings, float seconds, int seed) {
        float hex = BoardGeometry.height();
        for (int index = 0; index < pieces.size(); index++) {
            Piece piece = pieces.get(index);
            Vector3 landing = landings.get(index);
            float travel = (seconds - piece.launch()) / piece.flight(), uneven = .45f + 1.3f * random(seed, index + 340) * random(seed, index + 341);
            if (travel > 0 && travel < 1) {
                // Fragments leave the burst at about the height of its core and fly almost flat.
                point.set(ground).lerp(landing, travel).add(0, 0, size * .25f * (1 - travel));
                axis.set(landing).sub(ground).nor().scl(3);
                explosions.add(point, hex * .013f * uneven, .5f, 0, .6f, seed + index * 41, EARTH, axis);
            }
            float kickAge = (seconds - piece.landing()) / .8f;
            if (kickAge >= 0 && kickAge < 1) {
                float puff = hex * (.012f + .026f * (1 - (float) Math.exp(-kickAge * 4))) * (piece.marksGround() ? 1.5f : 1) * uneven;
                point.set(landing).add(0, 0, puff * .7f);
                explosions.add(point, puff, kickAge, 0, .45f * fadeOut(kickAge, .1f), seed + index * 43, EARTH, Vector3.Zero);
            }
        }
    }

    /**
     * Hands over a scorch mark for each piece of debris that has just landed in a ring around the target hex, sized for
     * the damage that ring takes, so the burned ground shows how far the shell reached. Debris landing in the target
     * hex leaves nothing more, as the shell's own crater already marks it. Each mark is handed over once.
     */
    void groundMarks(Consumer<GpuGroundDamage.Impact> receiver) {
        for (Blast blast : blasts) {
            groundMarks(blast, blast.seconds, receiver);
        }
    }

    /** A skipped flight has no live blast to advance. Resolve its landings without starting an animation. */
    void completedMarks(Vector3 ground, ResolvedAttack.Shot profile, UnitAttack attack, int key,
          Consumer<GpuGroundDamage.Impact> receiver) {
        if (attack.landscape == null) { return; }
        for (Blast blast : blasts) {
            if (blast.key == key) { return; } // A burst already seen during playback keeps its own clock.
        }
        var blast = new Blast(ground, null, profile, attack, key, fuelAirStrength, null);
        groundMarks(blast, Float.POSITIVE_INFINITY, receiver);
    }

    private static void groundMarks(Blast blast, float seconds, Consumer<GpuGroundDamage.Impact> receiver) {
        if (!leavesRingMarks(blast)) { return; }
        for (int index = 0; index < blast.pieces.size(); index++) {
            Piece piece = blast.pieces.get(index);
            boolean handled = blast.landed.get(index);
            if (handled || seconds < piece.landing()) { continue; }
            blast.landed.set(index);
            // One fragment per ring hex marks it, and a high-explosive shell's own crater marks its target hex.
            // A cluster round has no crater, so every bomblet marks, the target hex's included.
            if (!piece.marksGround() || !blast.onTerrain[index]) { continue; }
            blast.marks++;
            double damage = blast.style == Style.FUEL_AIR
                  ? fuelAirMarkDamage(blast.area, piece.ring(), blast.intensity)
                  : markDamage(blast.area, piece.ring()) * (blast.style == Style.CLUSTER ? 1 : .67 + .66 * random(blast.key, index + 360));
            ResolvedAttack.Shot markShot = blast.profile.withDamagePerHit(damage);
            receiver.accept(new GpuGroundDamage.Impact(blast.attack, "artillery-debris-" + index,
                  blast.ground.cpy(), blast.landings.get(index).cpy(), "bomb", markShot));
        }
        boolean allLanded = blast.landed.cardinality() == blast.pieces.size();
        if (allLanded && !blast.marksReported) {
            blast.marksReported = true;
            LOGGER.debug("[ArtilleryBlast] {} debris marks over R{} around {}", blast.marks,
                  blast.area.hexRadius(), blast.ground);
        }
    }

    /**
     * The damage a fuel-air round does in a ring, which sets how dark its charring is there: the fuel-air table's,
     * not the usual falloff (an Arrow IV's 20, 10 and 5), halved in thin air.
     */
    static double fuelAirMarkDamage(AreaEffect area, int ring, float intensity) {
        int damage = AreaEffectHelper.fuelAirRingDamage(area.hexRadius(), ring);
        return intensity < 1 ? Math.ceil(damage / 2.0) : damage;
    }

    /**
     * The damage one mark is sized for: a ring's damage for a high-explosive shell's debris, and a bomblet's share of
     * its hex's damage for a cluster round, so a cluster round freckles the ground with small marks. The rings of a large
     * missile, which deal more than a shell's, are marked in proportion: a mark stays well inside its hex.
     */
    static double markDamage(AreaEffect area, int ring) {
        int damage = area.ringDamage(ring);
        return area.cluster() ? (double) damage * BOMBLETS_PER_MARK / bombletsPerHex(damage)
              : damage * Math.min(1, LARGEST_RING_MARK / Math.max(1, area.ringDamage(1)));
    }

    /** Whether the blast has rings around its target to mark, and the attack and shot it needs to mark them. */
    private static boolean leavesRingMarks(Blast blast) {
        if (blast.area.hexRadius() == 0 || blast.profile == null) { return false; }
        return blast.attack != null && blast.attack.landscape != null;
    }

    /** Where a vertical line through {@code x}, {@code y} meets the installed terrain, searching well above and below. */
    static @Nullable Vector3 terrain(Function<Ray, BoardGeometry.Hit> landscape, float x, float y,
          float near) {
        float drop = BoardGeometry.height() * 8;
        var ray = new Ray(new Vector3(x, y, near + drop / 2), new Vector3(0, 0, -1));
        BoardGeometry.Hit hit = landscape.apply(ray);
        // A hit's distance is squared, as every landscape query reports it.
        return hit == null ? null : ray.getEndPoint(new Vector3(), (float) Math.sqrt(hit.distance()));
    }

    /** A hex's own seed, so its mines always lie in the same places and a shell nearby always marks the same spot. */
    static int hexSeed(Coords hex) {
        return hex.getX() * 7919 + hex.getY() * 104729 + 17;
    }

    /** 1 until {@code from}, then easing smoothly to 0 at the end of the layer's life. */
    static float fadeOut(float age, float from) {
        float fade = Math.clamp((age - from) / (1 - from), 0, 1);
        return 1 - fade * fade * (3 - 2 * fade);
    }

    /** A stable value in {@code [0, 1)} for one detail of one blast, so a paused or replayed blast never flickers. */
    static float random(int seed, int detail) {
        int hash = seed * 0x9E3779B1 + detail * 0x85EBCA6B;
        hash ^= hash >>> 15;
        hash *= 0x2C1B3C6D;
        hash ^= hash >>> 12;
        return (hash >>> 8) / (float) (1 << 24);
    }
}
