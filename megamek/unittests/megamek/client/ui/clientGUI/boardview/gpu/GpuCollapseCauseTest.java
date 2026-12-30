/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.withSettings;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import megamek.client.AbstractClient;
import megamek.client.Client;
import megamek.client.ui.clientGUI.boardview.BoardClientState;
import megamek.common.HexTarget;
import megamek.common.MMRandom;
import megamek.common.Player;
import megamek.common.Report;
import megamek.common.ToHitData;
import megamek.common.actions.ArtilleryAttackAction;
import megamek.common.actions.WeaponAttackAction;
import megamek.common.board.Board;
import megamek.common.board.BoardLocation;
import megamek.common.board.Coords;
import megamek.common.board.HexStructure;
import megamek.common.compute.Compute;
import megamek.common.enums.GamePhase;
import megamek.common.enums.MoveStepType;
import megamek.common.equipment.EquipmentType;
import megamek.common.game.Game;
import megamek.common.loaders.MekFileParser;
import megamek.common.moves.MovePath;
import megamek.common.net.packets.Packet;
import megamek.common.options.OptionsConstants;
import megamek.common.rolls.TargetRoll;
import megamek.common.units.BuildingTarget;
import megamek.common.units.Entity;
import megamek.common.units.EntityMovementType;
import megamek.common.units.Mek;
import megamek.common.units.ProneCause;
import megamek.common.units.Targetable;
import megamek.common.weapons.handlers.artillery.ArtilleryWeaponDistantFireHandler;
import megamek.server.Server;
import megamek.server.totalWarfare.TWGameManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;

/**
 * What brings a structure down, as a real game plays it: MegaMek's TWGameManager moves a unit or resolves its fire,
 * every packet for its player reaches a Client serialized, as over the network, and a GpuBoardSource captures its game.
 * <p>
 * A unit's weight: a walker's path stops before the step that broke the span (CF 90 under a 100-ton Atlas) and the
 * server sends only where it fell; a jumper's path lands on the roof (a light building, CF 15, under a 55-ton Dervish)
 * and the fall comes after it. Either way the playback puts the unit on the structure, brings the structure down under
 * it and drops it with the structure.
 * <p>
 * An attack: the server names the structures an attack's damage brought down. Each falls as that attack lands, though the
 * rules bring it down only as the phase ends, which then plays only the falls no attack is named for.
 */
class GpuCollapseCauseTest {
    private static final int LOCAL = 0, OPPONENT = 1;
    /** Milliseconds the server takes after sending a collapse, as a live server's damage, reports and saves do. */
    private static long collapsePause;
    /** How long after the server's work the last play's first collapse was taken, in nanoseconds. */
    private static long collapseTaken;
    private static final int MOVER = 1;
    /** Takes what the source shows after every packet the client has handled, or null. */
    private static java.util.function.Consumer<GpuBoardSource> watch;
    /** The 16x17 Grassland's span beside the dry ground at 1008, its deck a level up. */
    private static final Coords SPAN = new Coords(8, 7);
    private static final Coords BESIDE = new Coords(9, 7);
    /** A light building two levels tall on level grass at 1209, two hexes west of 1409. */
    private static final Coords ROOF = new Coords(11, 8);

    /** The complete walk, including its last step, must play once before the span gives way. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void theSpanGivesWayUnderTheUnitThatStepsOntoIt(boolean walksFirst) throws Exception {
        var frames = move("Atlas AS7-D.mtf", walksFirst ? new Coords(10, 7) : BESIDE, walksFirst ? 4 : 5, path -> {
            // From 1108 it walks south-west to 1008 and turns north-west to the span; from 1008 it faces the span.
            if (walksFirst) {
                path.addStep(MoveStepType.FORWARDS);
                path.addStep(MoveStepType.TURN_RIGHT);
            }
            path.addStep(MoveStepType.FORWARDS);
            path.addStep(MoveStepType.FORWARDS);
        }, Map.of());
        var events = frames.moved().timeline();
        var step = comesDownUnder(frames, SPAN, 1);
        assertEquals(walksFirst ? EntityMovementType.MOVE_RUN : EntityMovementType.MOVE_WALK, step.type());
        assertEquals(walksFirst ? List.of(new Coords(10, 7), BESIDE, BESIDE, SPAN) : List.of(BESIDE, SPAN),
              step.path().stream().map(BoardScene.Waypoint::coords).toList());
        if (walksFirst) {
            assertEquals(4, step.path().get(1).facing());
            assertEquals(5, step.path().get(2).facing());
        }
        assertEquals(2, events.stream().filter(event -> event instanceof BoardScene.Movement move
              && move.entityId() == MOVER).count(), "Only the walk and the fall should play");
    }

    /**
     * A live server sends the mover's path long after the collapse it caused; the playback still shows the walk onto the
     * span, the span giving way under it and the fall, never the walk again from where it started.
     */
    @Test
    void aSlowServerStillShowsTheWalkOntoTheSpanBeforeItGivesWay() throws Exception {
        collapsePause = 1500;
        try {
            var frames = move("Atlas AS7-D.mtf", BESIDE, 5, path -> {
                path.addStep(MoveStepType.FORWARDS);
                path.addStep(MoveStepType.FORWARDS);
            }, Map.of());
            var step = comesDownUnder(frames, SPAN, 1);
            assertEquals(BESIDE, step.path().getFirst().coords(), "It steps on from where it was last shown");
            assertEquals(1, frames.moved().timeline().stream()
                  .filter(event -> event instanceof BoardScene.Movement move && move.entityId() == MOVER
                        && move.path().getLast().coords().equals(SPAN) && move.path().getLast().elevation() > 0).count(),
                  "It walks onto the span once: " + brief(frames.moved().timeline()));
            // The move's last update ends the wait (GpuBoardSource#endsHeldMove), long before the hold would run out.
            assertTrue(collapseTaken < 1_000_000_000L, "Shown " + collapseTaken / 1_000_000 + " ms after the server's work");
        } finally {
            collapsePause = 0;
        }
    }

    /** A jump from 1409 over the rise at 1309 down onto the roof at 1209. */
    @Test
    void theRoofGivesWayUnderTheUnitThatJumpsOntoIt() throws Exception {
        var frames = move("Dervish DV-11DK.mtf", new Coords(13, 8), 5, path -> {
            path.addStep(MoveStepType.START_JUMP);
            path.addStep(MoveStepType.FORWARDS);
            path.addStep(MoveStepType.TURN_LEFT);
            path.addStep(MoveStepType.FORWARDS);
        }, Map.of("1209", "bldg_elev:2;building:1:0;bldg_cf:15"));
        var jump = comesDownUnder(frames, ROOF, 2);
        assertEquals(new Coords(13, 8), jump.path().getFirst().coords(), "The jump the server sent ends on the roof");
    }

    /**
     * An Atlas two hexes south of a light building (CF 10) brings it down with its AC/20 (20 a hit): the building comes
     * down with that shot, pushed away from the Atlas, whether or not a medium laser is fired after it.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aStrongHitPushesWhatItBringsDown(boolean laserAfter) throws Exception {
        var atlas = new Coords(11, 10);
        var frames = play("Atlas AS7-D.mtf", atlas, 0, Map.of("1209", "bldg_elev:2;building:1:0;bldg_cf:10"),
              GamePhase.FIRING, (manager, game, attacker) ->
                    fire(manager, game, attacker, laserAfter ? List.of("ISAC20", "ISMediumLaser") : List.of("ISAC20")));
        var events = frames.moved().timeline();
        var shots = shots(frames);
        assertEquals(laserAfter ? 2 : 1, shots.size(), brief(events));
        assertEquals(List.of(new HexStructure(ROOF, 0, false)), shots.getFirst().result().collapses(),
              "The server names what the AC/20 brought down");
        var fall = shots.getFirst().collapses().getFirst();
        assertEquals(ROOF, fall.coords());
        assertEquals(1, fall.strength(), .01f, "An AC/20 pushes at full strength");
        assertEquals(atlas, fall.from().coords(), "It falls away from the Atlas");
        assertTrue(events.stream().noneMatch(BoardScene.TileTransition.class::isInstance), "It falls once: " + brief(events));
    }

    /** A point-blank shot lands in the movement phase, and units still use the building until that ends: it falls then. */
    @Test
    void whatAShotOfTheMovementPhaseTakesDownStandsUntilThatPhaseEnds() throws Exception {
        var frames = play("Atlas AS7-D.mtf", new Coords(11, 10), 0, Map.of("1209", "bldg_elev:2;building:1:0;bldg_cf:10"),
              GamePhase.MOVEMENT, (manager, game, attacker) -> {
                  // As the server does for the time of the shot (TWGameManager#processPointblankShotCFR).
                  game.setPhase(GamePhase.FIRING);
                  fire(manager, game, attacker, List.of("ISAC20"));
                  manager.send(new Packet(megamek.common.net.enums.PacketCommand.PHASE_CHANGE, GamePhase.MOVEMENT_REPORT));
              });
        var shot = shots(frames).getFirst();
        assertEquals(List.of(new HexStructure(ROOF, 0, false)), shot.result().collapses());
        assertEquals(List.of(), shot.collapses());
        assertEquals(List.of(ROOF), frames.moved().timeline().stream().filter(BoardScene.TileTransition.class::isInstance)
              .flatMap(event -> ((BoardScene.TileTransition) event).collapses().stream())
              .map(BoardScene.TileTransition.Collapse::coords).toList());
    }

    /**
     * An Atlas's three Thumper shells of one phase, each on a light building of its own: each building comes down as its
     * own shell goes off, the next one's shell still in flight. The end of the phase, when the rules bring all three
     * down, plays no second fall and holds up nothing.
     */
    @Test
    void eachShellBringsItsOwnBuildingDownAsItLands() throws Exception {
        var targets = List.of(ROOF, new Coords(11, 12), new Coords(6, 11));
        var building = "bldg_elev:2;building:1:0;bldg_cf:10";
        var frames = shell(targets, targets.stream().collect(
              java.util.stream.Collectors.toMap(Coords::getBoardNum, at -> building)), gunner -> { });
        var shells = shots(frames);
        assertEquals(targets.stream().map(at -> List.of(new HexStructure(at, 0, false))).toList(),
              shells.stream().map(shell -> shell.result().collapses()).toList(), "Each shell takes its own building");
        var played = played(frames);
        for (int index = 0; index < targets.size(); index++) {
            assertEquals(played.landed().get(shells.get(index).result().id()), played.fell().get(targets.get(index)), .03,
                  "Building " + index + " comes down as its shell lands");
        }
        assertEquals(List.of(), frames.moved().timeline().stream().filter(BoardScene.TileTransition.class::isInstance).toList(),
              "The phase's end brings nothing more down");
    }

    /**
     * A Storm Raider stands on the roof at 1209, which one shell takes down, and a Dervish on a building that the next
     * leaves too weak to carry it (CF 45), for which the server names no attack. The Storm Raider falls with its building
     * as that shell lands, and only once, though the game has it up there until the phase ends; the Dervish's building
     * holds until then and comes down under it.
     */
    @Test
    void aUnitFallsOnceWithTheStructureItStandsOn() throws Exception {
        var weak = new Coords(11, 12);
        var frames = shell(List.of(ROOF, weak), Map.of(ROOF.getBoardNum(), "bldg_elev:2;building:2:0;bldg_cf:75",
              weak.getBoardNum(), "bldg_elev:2;building:3:0;bldg_cf:120"), gunner -> {
                  onRoof(add(gunner.getGame(), "Storm Raider STM-R4.mtf", 2, ROOF));
                  onRoof(add(gunner.getGame(), "Dervish DV-11DK.mtf", 3, weak));
              });
        var events = frames.moved().timeline();
        var shells = shots(frames);
        assertEquals(List.of(List.of(new HexStructure(ROOF, 0, false)), List.of()),
              shells.stream().map(shell -> shell.result().collapses()).toList());
        assertEquals(List.of("[2.0, 0.0] standing", "[0.0, 0.0] lying"), falls(events, 2), "Down with its roof, then off its feet");
        assertEquals(List.of("[2.0, 0.0] lying"), falls(events, 3), "Down with its roof as the phase ends");
        assertEquals(List.of(weak), events.stream().filter(BoardScene.TileTransition.class::isInstance)
              .flatMap(event -> ((BoardScene.TileTransition) event).collapses().stream())
              .map(BoardScene.TileTransition.Collapse::coords).toList(), "The phase's end brings down only the building left");
        var played = played(frames);
        double first = played.landed().get(shells.getFirst().result().id()), last = played.landed().get(shells.getLast().result().id());
        assertEquals(first, played.fell().get(ROOF), .03);
        assertEquals(first, played.down().get(2), .7, "The Storm Raider falls with its building: " + played.down());
        assertTrue(played.down().get(2) < last, "Before the next shell lands");
        assertTrue(played.fell().get(weak) > last && played.down().get(3) > last, "The Dervish's holds: " + played.down());
    }

    /**
     * A scheduled strike at 0809, the small warhead and the large one, from the end of the server's phase on: the building,
     * the woods, the water and the ground stay as they were in every frame until the one that brings the blast, and there
     * the blast comes before the ground it changed.
     */
    @ParameterizedTest
    @ValueSource(ints = { 1, 3 })
    void nothingAStrikeChangesShowsBeforeItsBlast(int type) throws Exception {
        List<GpuBoardSource.Frame> shown = new ArrayList<>();
        watch = source -> shown.add(source.takeFrame());
        GpuBoardSource.Frame initial;
        try {
            initial = play("Atlas AS7-D.mtf", new Coords(0, 0), 0, Map.of("1209", "bldg_elev:2;building:1:0;bldg_cf:15"),
                  GamePhase.FIRING, (manager, game, unit) -> {
                      manager.addScheduledNuke(new int[] { 7, 8, type });
                      call(manager, "endCurrentPhase");
                  }).initial();
        } finally {
            watch = null;
        }
        var before = initial.scene().tiles();
        int blast = 0;
        while (blast < shown.size() && shown.get(blast).timeline().stream().noneMatch(BoardScene.Detonation.class::isInstance)) {
            assertTrue(TerrainEdits.sameTerrain(before, shown.get(blast).scene().tiles(), false), "Frame " + blast + " already shows the strike's ground");
            blast++;
        }
        assertTrue(blast < shown.size(), "The strike plays");
        assertFalse(TerrainEdits.sameTerrain(before, shown.get(blast).scene().tiles(), false), "The strike changes the ground");
        var changes = shown.get(blast).timeline().stream().filter(event -> event instanceof BoardScene.Detonation
              || event instanceof BoardScene.SceneUpdate update && !TerrainEdits.sameTerrain(before, update.scene().tiles(), false)
              || event instanceof BoardScene.TileTransition).toList();
        assertInstanceOf(BoardScene.Detonation.class, changes.getFirst(), brief(changes));
    }

    /** A unit's falls in the timeline: the elevations it falls from and to, and how it ends up. */
    private static List<String> falls(List<BoardScene.Animation> events, int unit) {
        return events.stream().filter(BoardScene.Movement.class::isInstance).map(BoardScene.Movement.class::cast)
              .filter(move -> move.entityId() == unit).map(move -> move.path().stream().map(BoardScene.Waypoint::elevation).toList()
                    + (move.path().getLast().proneCause() == ProneCause.NONE ? " standing" : " lying")).toList();
    }

    private static void onRoof(Entity unit) {
        unit.setElevation(2);
        // The shells that take the roof from under it must not destroy it.
        for (int location = 0; location < unit.locations(); location++) { unit.initializeArmor(80, location); }
    }

    /** An Atlas far off fires a Thumper shell at each of the targets in turn, and the phase resolves, to its end. */
    private static Frames shell(List<Coords> targets, Map<String, String> structures, Outfit others) throws Exception {
        return play("Atlas AS7-D.mtf", new Coords(3, 3), 3, structures, GamePhase.OFFBOARD, atlas -> {
            atlas.addEquipment(EquipmentType.get("ISThumper"), Mek.LOC_LEFT_ARM);
            atlas.addEquipment(EquipmentType.get("ISThumperAmmo"), Mek.LOC_RIGHT_ARM);
            others.add(atlas);
        }, (manager, game, atlas) -> {
            int tube = atlas.getWeaponList().stream().filter(gun -> gun.getType() == EquipmentType.get("ISThumper"))
                  .findFirst().map(atlas::getEquipmentNum).orElseThrow();
            for (Coords at : targets) {
                var target = new HexTarget(at, game.getBoard(), Targetable.TYPE_HEX_ARTILLERY);
                var action = new ArtilleryAttackAction(MOVER, target.getTargetType(), target.getId(), tube, game);
                action.setTurnsTilHit(0);
                game.addAttack(new ArtilleryWeaponDistantFireHandler(
                      new ToHitData(TargetRoll.AUTOMATIC_SUCCESS, "a sure hit"), action, game, manager));
            }
            call(manager, "handleAttacks");
            call(manager, "applyBuildingDamage");
        });
    }

    /**
     * When each shot of a played timeline landed, each structure started to fall and each unit on a roof was down on the
     * ground, in playback seconds.
     */
    private record Played(Map<java.util.UUID, Double> landed, Map<Coords, Double> fell, Map<Integer, Double> down) { }

    private static Played played(Frames frames) {
        var played = new Played(new java.util.HashMap<>(), new java.util.HashMap<>(), new java.util.HashMap<>());
        var playback = new UnitPlayback();
        playback.accept(frames.initial().timeline(), frames.initial().scene(), ignored -> false);
        playback.accept(frames.moved().timeline(), frames.moved().scene(), ignored -> false);
        double clock = 0;
        for (int tick = 0; tick < 5000 && playback.busy(); tick++) {
            playback.advance(.02, UnitMotion.Speed.NORMAL);
            double now = clock += .02 * UnitMotion.Speed.NORMAL.rate;
            for (var shot : playback.attacks()) {
                if (shot.seconds >= shot.contactSeconds) { played.landed().putIfAbsent(shot.event.result().id(), now); }
            }
            var falls = new ArrayList<BoardScene.TileTransition.Collapse>();
            playback.takeHits().forEach(shot -> falls.addAll(shot.collapses()));
            if (playback.transition() != null) { falls.addAll(playback.transition().collapses()); }
            falls.forEach(fall -> played.fell().putIfAbsent(fall.coords(), now));
            for (int unit : List.of(2, 3)) {
                var motion = playback.motions.get(unit);
                if (motion != null && motion.position().z < BoardGeometry.LEVEL * .1f) { played.down().putIfAbsent(unit, now); }
            }
        }
        assertFalse(playback.busy());
        return played;
    }

    /**
     * An AC/20 bursts a fuel tank at 1209 (magnitude 30: 30 damage in its hex, 20 a hex out), whose explosion brings down
     * the building beside it: the explosion takes both, each falling away from the tank, and the shot takes neither.
     */
    @Test
    void aFuelTanksExplosionTakesWhatItBringsDown() throws Exception {
        var beside = ROOF.translated(2);
        var frames = play("Atlas AS7-D.mtf", new Coords(11, 10), 0,
              Map.of(ROOF.getBoardNum(), "fuel_tank_cf:10;fuel_tank_elev:2;fuel_tank_magn:30;fuel_tank:1:0",
                    beside.getBoardNum(), "bldg_elev:2;building:1:0;bldg_cf:15"),
              GamePhase.FIRING, (manager, game, attacker) -> fire(manager, game, attacker, List.of("ISAC20")));
        var events = frames.moved().timeline();
        var shot = events.stream().filter(BoardScene.Combat.class::isInstance).map(BoardScene.Combat.class::cast)
              .findFirst().orElseThrow(() -> new AssertionError("The shot plays: " + brief(events)));
        var explosion = events.stream().filter(BoardScene.Detonation.class::isInstance).map(BoardScene.Detonation.class::cast)
              .findFirst().orElseThrow(() -> new AssertionError("The tank's explosion plays: " + brief(events)));
        assertTrue(events.indexOf(shot) < events.indexOf(explosion), "after the shot: " + brief(events));
        assertEquals(List.of(), shot.result().collapses(), "The AC/20 takes neither");
        assertEquals(megamek.common.NuclearDetonation.Kind.EXPLOSION, explosion.result().kind());
        assertEquals(ROOF, explosion.result().coords());
        assertEquals(java.util.Set.of(ROOF, beside), java.util.Set.copyOf(explosion.collapses().stream()
              .map(BoardScene.TileTransition.Collapse::coords).toList()), brief(events));
        for (var fall : explosion.collapses()) {
            assertEquals(ROOF, fall.from().coords(), fall.coords() + " falls away from the tank");
        }
    }

    /**
     * The Atlas clears the light woods at 1209, shot after shot: the server names the hex on the attack that took the woods
     * down (ResolvedAttack#cleared), whose checkpoint names every tree the hex had, to break away from the Atlas as its
     * hit lands.
     */
    @Test
    void theTreesAnAttackTakesDownBreakAwayFromIt() throws Exception {
        var atlas = new Coords(11, 10);
        var frames = play("Atlas AS7-D.mtf", atlas, 0, Map.of(ROOF.getBoardNum(), "woods:1;foliage_elev:2"),
              GamePhase.FIRING, (manager, game, attacker) -> fire(manager, game, attacker,
                    List.of("ISAC20", "ISMediumLaser", "ISMediumLaser", "ISLRM20", "ISSRM6"), Targetable.TYPE_HEX_CLEAR,
                    new megamek.common.HexTarget(ROOF, game.getBoard(), Targetable.TYPE_HEX_CLEAR).getId()));
        var trees = frames.initial().scene().tile(ROOF).features().stream()
              .filter(feature -> feature.kind() == BoardScene.FeatureKind.TREE).toList();
        assertFalse(trees.isEmpty(), "The woods stand");
        var events = frames.moved().timeline();
        var broken = events.stream().filter(event -> event instanceof BoardScene.SceneUpdate update
              && !update.broken().isEmpty()).map(BoardScene.SceneUpdate.class::cast).toList();
        assertEquals(1, broken.size(), "One attack takes the woods down: " + brief(events));
        var update = broken.getFirst();
        var shots = events.subList(0, events.indexOf(update)).stream().filter(BoardScene.Combat.class::isInstance)
              .map(BoardScene.Combat.class::cast).toList();
        assertFalse(shots.isEmpty(), "After its shot");
        assertEquals(List.of(BoardLocation.of(ROOF, 0)), shots.getLast().result().cleared(), "The server names the hex it cleared");
        assertEquals(1, events.stream().filter(BoardScene.Combat.class::isInstance)
              .filter(shot -> !((BoardScene.Combat) shot).result().cleared().isEmpty()).count(), "One shot cleared it");
        assertEquals(List.of(ROOF), update.broken().stream().map(BoardScene.Detonation.Felled::coords).toList());
        assertEquals(java.util.Set.copyOf(trees), java.util.Set.copyOf(update.broken().getFirst().trees()),
              "Every tree the woods had");
        assertEquals(atlas, update.hit().from().coords(), "Away from the Atlas");
    }

    /**
     * An Alamo strike at 1209: its crater (a hex's ring) takes the building at 1210 and its blast brings down the
     * building at 1211, two hexes out, and the board's bridges. What its own checkpoint shows gone comes down right after
     * its flash, the crater's building among them; the rest as the phase ends (TWGameManager#applyBuildingDamage). All of
     * it falls away from ground zero at full strength.
     */
    @Test
    void aNuclearStrikePushesWhatItBringsDownAwayFromGroundZero() throws Exception {
        var groundZero = ROOF;
        var crater = new Coords(11, 9);
        var blast = new Coords(11, 10);
        var frames = play("Atlas AS7-D.mtf", new Coords(4, 4), 0,
              Map.of("1210", "bldg_elev:2;building:1:0;bldg_cf:40", "1211", "bldg_elev:2;building:1:0;bldg_cf:40"),
              GamePhase.FIRING, (manager, game, unit) -> {
                  manager.addScheduledNuke(new int[] { groundZero.getX(), groundZero.getY(), 2 });
                  call(manager, "resolveScheduledNukes");
                  call(manager, "applyBuildingDamage");
              });
        var events = frames.moved().timeline();
        var strike = events.stream().filter(BoardScene.Detonation.class::isInstance).map(BoardScene.Detonation.class::cast)
              .findFirst().orElseThrow(() -> new AssertionError("The strike plays: " + brief(events)));
        var falls = strike.collapses();
        assertTrue(falls.stream().anyMatch(fall -> fall.coords().equals(crater)),
              "The crater's building comes down with the strike: " + brief(events));
        assertTrue(falls.stream().anyMatch(fall -> fall.coords().equals(blast)),
              "The blast's building, which the rules bring down at the phase's end, falls with the strike's front too: "
                    + brief(events));
        for (var fall : falls) {
            assertEquals(1, fall.strength(), .01f, fall.coords() + " comes down at full strength");
            assertEquals(groundZero, fall.from().coords(), fall.coords() + " falls away from ground zero");
        }
    }

    private static List<BoardScene.Combat> shots(Frames frames) {
        return frames.moved().timeline().stream().filter(BoardScene.Combat.class::isInstance).map(BoardScene.Combat.class::cast).toList();
    }

    /** The timeline in short: each event's kind and, for a scene change, the hexes it brings down. */
    private static String brief(List<BoardScene.Animation> events) {
        return events.stream().map(event -> event instanceof BoardScene.TileTransition transition
              ? "TileTransition" + transition.collapses().stream().map(fall -> fall.coords().getBoardNum()).toList()
              : event.getClass().getSimpleName()).toList().toString();
    }

    /** The attacker fires {@code weapons} at the structure at 1209, and the firing phase resolves, to its end. */
    private static void fire(TWGameManager manager, Game game, Entity attacker, List<String> weapons) throws Exception {
        fire(manager, game, attacker, weapons, Targetable.TYPE_BUILDING, new BuildingTarget(ROOF, game.getBoard(), false).getId());
    }

    /** The attacker fires {@code weapons} at the target, and the firing phase resolves, to its end. */
    private static void fire(TWGameManager manager, Game game, Entity attacker, List<String> weapons, int targetType,
          int target) throws Exception {
        for (String weapon : weapons) {
            int mount = attacker.getWeaponList().stream()
                  .filter(gun -> gun.getType() == EquipmentType.get(weapon) && !gun.isRearMounted())
                  .findFirst().map(attacker::getEquipmentNum).orElseThrow();
            game.addAction(new WeaponAttackAction(MOVER, targetType, target, mount));
        }
        call(manager, "resolveOnlyWeaponAttacks");
        manager.assignAMS();
        call(manager, "handleAttacks");
        call(manager, "applyBuildingDamage");
    }

    private static void call(TWGameManager manager, String method) throws ReflectiveOperationException {
        Method declared = TWGameManager.class.getDeclaredMethod(method);
        declared.setAccessible(true);
        declared.invoke(manager);
    }

    /**
     * The move right before the structure at {@code at} comes down ends on it, standing {@code top} levels up; the
     * structure carries the unit there as its load; the unit falls with it to where the game has it; and played, it is
     * up on the structure as the structure starts to give way and ends where the game has it.
     */
    private static BoardScene.Movement comesDownUnder(Frames frames, Coords at, float top) {
        List<BoardScene.Animation> events = frames.moved().timeline();
        int collapse = -1;
        for (int index = 0; index < events.size(); index++) {
            if (events.get(index) instanceof BoardScene.TileTransition transition && transition.collapses(at)) { collapse = index; }
        }
        assertTrue(collapse > 0, "The structure comes down after the unit gets onto it: " + events);
        var transition = (BoardScene.TileTransition) events.get(collapse);
        var onto = (BoardScene.Movement) events.get(collapse - 1);
        var on = onto.path().getLast();
        assertEquals(MOVER, onto.entityId());
        assertEquals(at, on.coords());
        assertEquals(top, on.elevation(), .01f, "It stands on the structure");
        assertEquals(ProneCause.NONE, on.proneCause());
        assertEquals(List.of(on), transition.collapses().getFirst().loads(), "Its weight is on it as it gives way");
        var fallen = shown(new UnitPlayback(), frames.moved().scene());
        var fall = (BoardScene.Movement) events.get(collapse + 1);
        assertEquals(MOVER, fall.entityId());
        assertEquals(List.of(on, fallen), fall.path(), "It falls with the structure to where the game has it");
        assertEquals(0, fallen.elevation(), .01f);
        var playback = new UnitPlayback();
        playback.accept(frames.initial().timeline(), frames.initial().scene(), ignored -> false);
        playback.accept(events, frames.moved().scene(), ignored -> false);
        org.megamek.render.math.Vector3 atCollapse = null;
        boolean arrived = false;
        for (int tick = 0; tick < 2000 && playback.busy(); tick++) {
            playback.advance(.02, UnitMotion.Speed.NORMAL);
            // Its checkpoint comes after the collapse and the fall: it is never shown back where it started meanwhile.
            boolean there = shown(playback, frames.moved().scene()).coords().equals(at);
            assertTrue(there || !arrived, "Once on the structure it stays there");
            arrived |= there;
            if (atCollapse == null && playback.transition() == transition) {
                atCollapse = new org.megamek.render.math.Vector3(playback.motions.get(MOVER).position());
            }
        }
        assertFalse(playback.busy());
        assertNotNull(atCollapse, "The collapse played");
        var up = BoardGeometry.center(at, top);
        assertEquals(up.x, atCollapse.x, 1, "Over the structure when it starts to give way: " + atCollapse);
        assertTrue(atCollapse.z > (up.z + BoardGeometry.center(at, 0).z) / 2, "Up on it: " + atCollapse + " vs " + up);
        assertEquals(fallen, shown(playback, frames.moved().scene()));
        return onto;
    }

    private static BoardScene.Waypoint shown(UnitPlayback playback, BoardScene scene) {
        return playback.present(scene).units().stream().filter(unit -> unit.id() == MOVER).findFirst().orElseThrow().location();
    }

    private record Frames(GpuBoardSource.Frame initial, GpuBoardSource.Frame moved) { }

    /**
     * Moves {@code unit}, from {@code start} facing {@code facing}, along {@code steps} in a movement phase, as its owner
     * sends it, on the 16x17 Grassland with {@code structures} (hex number to terrain) added.
     */
    private static Frames move(String unit, Coords start, int facing, java.util.function.Consumer<MovePath> steps,
          Map<String, String> structures) throws Exception {
        return play(unit, start, facing, structures, GamePhase.MOVEMENT, (manager, game, mover) -> {
            var path = new MovePath(game, mover);
            steps.accept(path);
            // As TWGameManager.receiveMovement handles the owner's packet, without its turn checks.
            var handler = Class.forName("megamek.server.totalWarfare.MovePathHandler")
                  .getDeclaredConstructor(TWGameManager.class, Entity.class, MovePath.class, Map.class);
            handler.setAccessible(true);
            Object moving = handler.newInstance(manager, mover, path, null);
            Method process = moving.getClass().getDeclaredMethod("processMovement");
            process.setAccessible(true);
            process.invoke(moving);
            call(manager, "applyAffectedBuildings");
        });
    }

    /** The server's part of a phase, given its manager, its game and the unit. */
    private interface ServerWork {
        void run(TWGameManager manager, Game game, Entity unit) throws Exception;
    }

    /**
     * Plays {@code work}, the server's part of a {@code phase}, with {@code unit} at {@code start} facing {@code facing},
     * on the 16x17 Grassland with {@code structures} (hex number to terrain) added: the frames before it and after it,
     * up to the first scene change it brought.
     */
    private static Frames play(String unit, Coords start, int facing, Map<String, String> structures, GamePhase phase,
          ServerWork work) throws Exception {
        return play(unit, start, facing, structures, phase, ignored -> { }, work);
    }

    /** What a play adds to its unit before the game starts. */
    private interface Outfit {
        void add(Entity unit) throws Exception;
    }

    private static Frames play(String unit, Coords start, int facing, Map<String, String> structures, GamePhase phase,
          Outfit outfit, ServerWork work) throws Exception {
        Compute.setRNG(new MMRandom() {
            private final java.util.Random others = new java.util.Random(7);
            @Override public int randomInt(int maxValue) { return maxValue == 6 ? 4 : others.nextInt(maxValue); }
            @Override public float randomFloat() { return .5f; }
        });
        TWGameManager manager = mock(TWGameManager.class, withSettings().useConstructor()
              .defaultAnswer(Answers.CALLS_REAL_METHODS));
        doNothing().when(manager).autoSave();
        Game game = manager.getGame();
        // The manager loads the saved mmconf/gameoptions.xml; these plays use the default options.
        game.setOptions(new megamek.common.options.GameOptions());
        game.getOptions().getOption(OptionsConstants.BASE_MAX_NUMBER_ROUND_SAVES).setValue(0);
        Board board = new Board();
        var file = java.nio.file.Files.createTempFile("weight-collapse", ".board");
        List<String> lines = new ArrayList<>();
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of("data/boards/AGoAC Maps/16x17 Grassland 2.board"))) {
            String hex = line.startsWith("hex ") ? line.substring(4, 8) : null;
            lines.add(hex != null && structures.containsKey(hex)
                  ? "hex " + hex + " " + line.split(" ", 4)[2] + " \"" + structures.get(hex) + "\" \"grass\"" : line);
        }
        java.nio.file.Files.write(file, lines);
        try { board.load(file.toFile()); } finally { java.nio.file.Files.delete(file); }
        game.setBoard(board);
        Client client = new Client("Irregulars", "localhost", 0);
        client.setLocalPlayerNumber(LOCAL);
        for (Player player : List.of(new Player(LOCAL, "Irregulars"), new Player(OPPONENT, "Princess"))) {
            player.setTeam(player.getId() + 1);
            game.addPlayer(player.getId(), player);
            client.getGame().addPlayer(player.getId(), player.copy());
        }
        Entity mover = add(game, unit, MOVER, start);
        mover.setFacing(facing);
        mover.setSecondaryFacing(facing);
        outfit.add(mover);
        mover.loadAllWeapons();
        game.setupTeams();
        game.createVictoryConditions();
        game.setCurrentRound(1);
        game.addReports(new ArrayList<>(List.of(new Report(2000))));
        game.setPhase(phase);
        Method handle = AbstractClient.class.getDeclaredMethod("handlePacket", Packet.class);
        handle.setAccessible(true);
        GpuBoardSource[] opened = new GpuBoardSource[1];
        Server server = mock(Server.class, invocation -> {
            Object[] arguments = invocation.getArguments();
            if (invocation.getMethod().getName().equals("getGame")) { return game; }
            if (invocation.getMethod().getName().equals("send") && (arguments.length == 1 || arguments[0].equals(LOCAL))) {
                Packet received = received((Packet) arguments[arguments.length - 1]);
                SwingUtilities.invokeAndWait(() -> {
                    try { handle.invoke(client, received); } catch (ReflectiveOperationException failure) {
                        throw new IllegalStateException(failure);
                    }
                });
                if (received.command() == megamek.common.net.enums.PacketCommand.BLDG_COLLAPSE) { Thread.sleep(collapsePause); }
                if (watch != null && opened[0] != null) { watch.accept(opened[0]); }
            }
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        });
        GpuBoardSource source = null;
        try (var servers = mockStatic(Server.class)) {
            servers.when(Server::getServerInstance).thenReturn(server);
            manager.sendCurrentInfo(LOCAL);
            FutureTask<GpuBoardSource> created = new FutureTask<>(() -> {
                var view = new BoardClientState(client.getGame(), null, null, 0, null);
                view.setLocalPlayer(LOCAL);
                return new GpuBoardSource(view, JPanel::new);
            });
            SwingUtilities.invokeAndWait(created);
            source = created.get();
            var initial = source.takeFrame();
            opened[0] = source;
            work.run(manager, game, mover);
            long done = System.nanoTime();
            collapseTaken = Long.MAX_VALUE;
            // A collapse no path follows waits out the source's hold; its timer then captures it. The scene shows each
            // added structure gone by then.
            List<Coords> added = structures.keySet().stream().map(hex ->
                  new Coords(Integer.parseInt(hex.substring(0, 2)) - 1, Integer.parseInt(hex.substring(2)) - 1)).toList();
            List<BoardScene.Animation> timeline = new ArrayList<>();
            GpuBoardSource.Frame moved = null;
            for (long deadline = System.nanoTime() + 5_000_000_000L; System.nanoTime() < deadline
                  && (moved == null || (added.isEmpty() ? timeline.stream().noneMatch(BoardScene.TileTransition.class::isInstance)
                        : !gone(moved.scene(), added))); ) {
                Thread.sleep(50);
                SwingUtilities.invokeAndWait(() -> { });
                moved = source.takeFrame();
                timeline.addAll(moved.timeline());
                if (collapseTaken == Long.MAX_VALUE && moved.timeline().stream().anyMatch(BoardScene.TileTransition.class::isInstance)) {
                    collapseTaken = System.nanoTime() - done;
                }
            }
            return new Frames(initial, moved.withTimeline(timeline));
        } finally {
            Compute.setRNG(MMRandom.R_DEFAULT);
            if (source != null) {
                GpuBoardSource closing = source;
                SwingUtilities.invokeAndWait(closing::close);
            }
        }
    }

    /** Whether the structures or woods at the hexes are gone from the scene. */
    private static boolean gone(BoardScene scene, List<Coords> hexes) {
        return hexes.stream().map(scene::tile).noneMatch(tile -> BoardScene.TileTransition.structure(tile, false) || BoardScene.TileTransition.structure(tile, true)
              || tile.features().stream().anyMatch(feature -> feature.kind() == BoardScene.FeatureKind.TREE));
    }

    /** The packet as the client receives it: a copy, never the server's own objects. */
    private static Packet received(Packet packet) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ObjectOutputStream(bytes)) { out.writeObject(packet); }
        try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) { return (Packet) in.readObject(); }
    }

    private static Entity add(Game game, String file, int id, Coords position) throws Exception {
        Entity entity = new MekFileParser(new File("testresources/megamek/common/units/" + file)).getEntity();
        entity.setId(id);
        entity.setOwner(game.getPlayer(LOCAL));
        entity.setPosition(position);
        entity.setDeployed(true);
        game.addEntity(entity, false);
        return entity;
    }
}
