/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.server.totalWarfare;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Vector;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import megamek.common.Hex;
import megamek.common.HexTarget;
import megamek.common.NuclearDetonation;
import megamek.common.OffBoardDirection;
import megamek.common.Player;
import megamek.common.ResolvedAttack;
import megamek.common.ToHitData;
import megamek.common.actions.ArtilleryAttackAction;
import megamek.common.actions.KickAttackAction;
import megamek.common.actions.WeaponAttackAction;
import megamek.common.battleArmor.BattleArmor;
import megamek.common.board.Board;
import megamek.common.board.Coords;
import megamek.common.board.HexStructure;
import megamek.common.compute.Compute;
import megamek.common.compute.scatter.Scatter;
import megamek.common.compute.scatter.ScatterResult;
import megamek.common.enums.GamePhase;
import megamek.common.equipment.AmmoMounted;
import megamek.common.equipment.AmmoType;
import megamek.common.equipment.EquipmentType;
import megamek.common.equipment.EquipmentTypeLookup;
import megamek.common.equipment.WeaponMounted;
import megamek.common.equipment.WeaponType;
import megamek.common.game.Game;
import megamek.common.net.enums.PacketCommand;
import megamek.common.net.packets.Packet;
import megamek.common.options.OptionsConstants;
import megamek.common.rolls.TargetRoll;
import megamek.common.rules.RulesManager;
import megamek.common.units.Aero;
import megamek.common.units.BipedMek;
import megamek.common.units.BuildingTarget;
import megamek.common.units.Crew;
import megamek.common.units.CrewType;
import megamek.common.units.Dropship;
import megamek.common.units.Entity;
import megamek.common.units.IBuilding;
import megamek.common.units.Mek;
import megamek.common.units.Targetable;
import megamek.common.units.Terrain;
import megamek.common.units.Terrains;
import megamek.common.weapons.Weapon;
import megamek.common.weapons.handlers.AttackHandler;
import megamek.common.weapons.handlers.CapitalLaserBayOrbitalBombardmentHandler;
import megamek.common.weapons.handlers.artillery.ArtilleryBayWeaponDistantFireHandler;
import megamek.common.weapons.handlers.artillery.ArtilleryWeaponDistantFireHandler;
import megamek.common.weapons.handlers.mrm.MRMSaturationHandler;
import megamek.server.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/**
 * Real resolutions against real structures: the attack that takes a structure hex's construction factor to zero names it
 * (ResolvedAttack#collapses) once, in the packets sent before the next attack's; the rules bring it down at the phase's
 * end.
 */
class StructureCollapseServerTest {
    private static final int WIDTH = 16;
    /** What the first player's client gets, in order. */
    private final List<Packet> packets = new ArrayList<>();
    private final Hex[] hexes = Stream.generate(Hex::new).limit(WIDTH * WIDTH).toArray(Hex[]::new);
    private TWGameManager manager;
    private Game game;
    private RulesManager rules;
    private MockedStatic<Server> servers;

    @BeforeEach
    void setUp() {
        EquipmentType.initializeTypes();
        rules = Game.rulesManager;
        Server server = mock(Server.class, call -> {
            if (call.getMethod().getName().equals("send") && (call.getArguments().length == 1
                  || call.getArgument(0).equals(0))) { packets.add(call.getArgument(call.getArguments().length - 1)); }
            return call.getMethod().getName().equals("getGame") ? game : null;
        });
        servers = mockStatic(Server.class);
        servers.when(Server::getServerInstance).thenReturn(server);
        manager = new TWGameManager();
        game = manager.getGame();
        game.getOptions().initialize();
        game.initializeRulesManager(OptionsConstants.RULES_TW);
        for (int id = 0; id < 2; id++) {
            game.addPlayer(id, new Player(id, "Player " + id));
            game.getPlayer(id).setTeam(id + 1);
        }
    }

    @AfterEach
    void tearDown() {
        servers.close();
        Game.rulesManager = rules;
    }

    /**
     * Shells of off-board Long Toms coming down in one phase, as on a walled city: each names what it brought down
     * itself, its neighbours too, and nothing twice, before the next one's packets.
     */
    @Test
    void eachOffBoardShellNamesWhatItBringsDownBeforeTheNext() throws Exception {
        building(new Coords(2, 2), 40, 0);
        building(new Coords(12, 2), 150, 0);
        // Two hexes of one building, side by side: a shell on the first reaches the second.
        Coords west = new Coords(7, 10), east = west.translated(3);
        building(west, 40, 1 << 3);
        building(east, 40, 1);
        startBoard();
        for (Coords at : List.of(new Coords(2, 2), new Coords(12, 2), west, west, new Coords(12, 2))) { fire(at); }

        game.setPhase(GamePhase.OFFBOARD);
        manager.handleAttacks();

        assertEquals(List.of(List.of(at(new Coords(2, 2))), List.of(), List.of(at(west), at(east)), List.of(),
              List.of(at(new Coords(12, 2)))), collapses());
        assertPhaseEndBringsDownWhatWasNamed();
    }

    /**
     * The shell that takes a building past half of its hexes brings down the rest with them (TW p. 176): it names them
     * too, once, and a later one that strikes them names nothing. A building at exactly half keeps the rest. What the
     * shells name is what the rules bring down at the phase's end.
     */
    @ParameterizedTest
    @ValueSource(strings = { "building", "own floors", "Castle Brian" })
    void theShellThatTakesABuildingPastHalfNamesTheRest(String kind) throws Exception {
        column(3, 2, 1, 1, 1000, 1000);
        column(12, 2, 1, 1, 1000, 1, 1000, 1, 1);
        if (kind.equals("Castle Brian")) {
            for (Hex hex : hexes) {
                if (hex.containsTerrain(Terrains.BUILDING)) { hex.addTerrain(new Terrain(Terrains.BLDG_CLASS, IBuilding.CASTLE_BRIAN)); }
            }
        }
        startBoard();
        game.getOptions().getOption(OptionsConstants.ADVANCED_BUILDING_EXPANDED_CF).setValue(kind.equals("own floors"));
        for (Coords at : List.of(new Coords(3, 2), new Coords(12, 2), new Coords(12, 8), new Coords(12, 5))) { fire(at); }
        game.setPhase(GamePhase.OFFBOARD);
        manager.handleAttacks();
        assertEquals(List.of(Set.of(at(3, 2), at(3, 3)), Set.of(at(12, 2), at(12, 3)),
              Set.of(at(12, 8), at(12, 7), at(12, 6), at(12, 5), at(12, 4)), Set.of()),
              collapses().stream().map(Set::copyOf).toList());
        assertPhaseEndBringsDownWhatWasNamed();
    }

    /** A bridge's spans fall with those that cut them off from both banks (TO:AR p. 115): the shell names them too. */
    @Test
    void theShellThatCutsABridgesSpansOffNamesThem() throws Exception {
        bridge(1000, 1000, 1, 1000, 1000, 1, 1000, 1000, 1000);
        fire(new Coords(8, 3));
        fire(new Coords(8, 6));
        game.setPhase(GamePhase.OFFBOARD);
        manager.handleAttacks();
        assertEquals(List.of(List.of(span(3)), List.of(span(6), span(4), span(5))), collapses());
        assertPhaseEndBringsDownWhatWasNamed();
    }

    /**
     * A bridge stands on its far bank while half of it does. The shell that leaves less, with the span it cuts off,
     * brings down all the rest (TW p. 62).
     */
    @Test
    void theShellThatTakesMoreThanHalfABridgeNamesTheRest() throws Exception {
        bridge(1, 1000, 1000, 1, 1000, 1000, 1000);
        fire(new Coords(8, 1));
        fire(new Coords(8, 4));
        game.setPhase(GamePhase.OFFBOARD);
        manager.handleAttacks();
        assertEquals(List.of(Set.of(span(1)), Set.of(span(4), span(2), span(3), span(5), span(6), span(7))),
              collapses().stream().map(Set::copyOf).toList());
        assertPhaseEndBringsDownWhatWasNamed();
    }

    /** A bridge down the column 8 from the row 1, with a construction factor for each hex, on the board. */
    private void bridge(int... factors) {
        for (int index = 0; index < factors.length; index++) {
            Hex hex = hexes[(index + 1) * WIDTH + 8];
            hex.addTerrain(new Terrain(Terrains.BRIDGE, 1, true, 1 | 1 << 3));
            hex.addTerrain(new Terrain(Terrains.BRIDGE_CF, factors[index]));
            hex.addTerrain(new Terrain(Terrains.BRIDGE_ELEV, 1));
        }
        startBoard();
    }

    /** Shells of one bay, which a miss scatters apart: each names what it hit, and the one off the board nothing. */
    @ParameterizedTest
    @EnumSource(value = AmmoType.Munitions.class, names = { "M_STANDARD", "M_DAVY_CROCKETT_M" })
    void eachShellOfAScatteredBayNamesItsOwnHex(AmmoType.Munitions munition) throws Exception {
        Coords first = new Coords(3, 3), second = new Coords(12, 3);
        building(first, 40, 0);
        building(second, 40, 0);
        startBoard();
        var ship = add(new Dropship(), new Coords(8, 12));
        var bay = (WeaponMounted) ship.addEquipment(EquipmentType.get(EquipmentTypeLookup.ARTILLERY_BAY), Aero.LOC_NOSE);
        var longTomType = (WeaponType) EquipmentType.get("ISLongTom");
        var ammo = (AmmoMounted) ship.addEquipment(munition(longTomType, munition), Aero.LOC_NOSE);
        for (int gun = 0; gun < 3; gun++) {
            var longTom = (WeaponMounted) ship.addEquipment(longTomType, Aero.LOC_NOSE);
            longTom.setLinked(ammo);
            bay.addWeaponToBay(longTom);
        }
        bay.addAmmoToBay(ammo);
        bay.setLinked(ammo);
        var action = new ArtilleryAttackAction(ship.getId(), Targetable.TYPE_HEX_ARTILLERY,
              HexTarget.locationToId(at(new Coords(8, 3)).hex()), ship.getEquipmentNum(bay), game);
        action.setAmmoId(ship.getEquipmentNum(ammo));
        while (action.getTurnsTilHit() > 0) { action.decrementTurnsTilHit(); }
        var handler = new ArtilleryBayWeaponDistantFireHandler(new ToHitData(13, "always misses"), action, game, manager);
        try (var scatter = mockStatic(Scatter.class, CALLS_REAL_METHODS)) {
            scatter.when(() -> Scatter.omnidirectional(any(), anyInt())).thenReturn(new ScatterResult(first, 5),
                  new ScatterResult(second, 4), new ScatterResult(new Coords(8, -3), 6));
            manager.resolveAttack(handler, GamePhase.OFFBOARD, new Vector<>());
        }
        // The first nuclear shell's blast reaches both.
        assertEquals(munition == AmmoType.Munitions.M_STANDARD ? List.of(List.of(at(first)), List.of(at(second)), List.of())
              : List.of(List.of(at(first), at(second)), List.of(), List.of()), collapses());
    }

    /**
     * A shot from the next hex that misses the unit inside strikes the building (TW p. 171), so it names the hex it
     * brings down; the shot of the unit's own missile defense, shown after the miss, does not.
     */
    @ParameterizedTest
    @ValueSource(strings = { "ISPPC", "ISLRM20" })
    void aMissFromTheNextHexNamesTheBuildingItStrikes(String name) throws Exception {
        Coords at = new Coords(8, 8);
        building(at, 1, 0);
        startBoard();
        Mek shooter = mek(at.translated(0));
        shooter.setFacing(3);
        Mek inside = mek(at);
        var weapon = (WeaponMounted) shooter.addEquipment(EquipmentType.get(name), Mek.LOC_RIGHT_ARM);
        var action = new WeaponAttackAction(shooter.getId(), inside.getId(), shooter.getEquipmentNum(weapon));
        if (name.equals("ISLRM20")) {
            weapon.setLinked(shooter.addEquipment(EquipmentType.get("IS Ammo LRM-20"), Mek.LOC_LEFT_TORSO));
            var defense = (WeaponMounted) inside.addEquipment(EquipmentType.get("ISAMS"), Mek.LOC_LEFT_ARM);
            defense.setLinked(inside.addEquipment(EquipmentType.get("IS Ammo AMS"), Mek.LOC_LEFT_ARM));
            action.addCounterEquipment(defense);
        }
        resolve(weapon, new ToHitData(13, "always misses"), action);

        for (var attack : attacks()) {
            assertEquals(attack.shot().defensive() ? List.of() : List.of(at(at)), attack.collapses());
        }
        assertEquals(name.equals("ISLRM20") ? 2 : 1, attacks().size());
    }

    /** A kick from the building's next hex that misses the unit inside strikes the building too. */
    @Test
    void aMissedKickNamesTheBuildingItStrikes() {
        Coords at = new Coords(8, 8);
        building(at, 1, 1);
        building(at.translated(0), 40, 1 << 3);
        startBoard();
        Mek kicker = mek(at.translated(0));
        kicker.setFacing(3);
        kicker.getCrew().setPiloting(20, 0);
        game.setPhase(GamePhase.PHYSICAL);
        Mek inside = mek(at);
        inside.setOwner(game.getPlayer(1));
        game.addAction(new KickAttackAction(kicker.getId(), Targetable.TYPE_ENTITY, inside.getId(), KickAttackAction.RIGHT));
        manager.resolvePhysicalAttacks();
        var kick = attacks().getFirst();
        assertFalse(kick.hit());
        assertEquals(List.of(at(at)), kick.collapses());
    }

    /** A Castle Brian's construction factor is capital: a Long Tom's shell takes its last points as any other's. */
    @Test
    void aShellNamesTheCastleBrianItBringsDown() throws Exception {
        Coords at = new Coords(8, 8);
        castle(at, 1);
        fire(at);
        game.setPhase(GamePhase.OFFBOARD);
        manager.handleAttacks();
        assertEquals(List.of(List.of(at(at))), collapses());
    }

    /**
     * With a construction factor for each floor (TO:AR p. 120) a hex falls with its lowest floor, or its last: named
     * once however many floors one shell takes, and not when it only gets shorter.
     */
    @Test
    void aHexWithItsOwnFloorsIsNamedOnceWhenItFallsAndNotWhenItGetsShorter() throws Exception {
        Coords whole = new Coords(3, 3), upper = new Coords(12, 3);
        building(whole, 40, 0);
        building(upper, 40, 0);
        startBoard();
        game.getOptions().getOption(OptionsConstants.ADVANCED_BUILDING_EXPANDED_CF).setValue(true);
        fire(whole);
        game.setPhase(GamePhase.OFFBOARD);
        manager.handleAttacks();
        assertEquals(List.of(List.of(at(whole))), collapses());

        packets.clear();
        Mek shooter = mek(new Coords(12, 5));
        var building = game.getBoard().getBuildingAt(upper);
        for (int floor : new int[] { 1, 0 }) {
            var handler = mock(AttackHandler.class);
            when(handler.handle(any(), any())).thenAnswer(call -> {
                manager.sendAttackAnimation(shooter, new BuildingTarget(upper, game.getBoard(), false),
                      ResolvedAttack.Kind.SHOT, -1, Entity.LOC_NONE, true);
                manager.damageBuilding(building, 40, " absorbs ", upper, floor, shooter, false);
                return false;
            });
            manager.resolveAttack(handler, GamePhase.FIRING, new Vector<>());
        }
        assertEquals(List.of(List.of(), List.of(at(upper))), collapses());
    }

    /** What stands at a nuclear strike's ground zero falls, though its blast left it standing: the strike names it. */
    @Test
    void aStrikeNamesTheCastleBrianAtItsGroundZero() {
        Coords at = new Coords(8, 8);
        castle(at, 100);
        manager.addScheduledNuke(new int[] { at.getX(), at.getY(), 100, 50, 1, 0 });
        manager.resolveScheduledNukes();
        assertEquals(List.of(at(at)), detonations().getLast().collapses());
    }

    /** Attacks whose own handlers resolve their area damage are shown as any other, and name what they bring down. */
    @ParameterizedTest
    @CsvSource({ "ISMekMortar8, Airburst", "ISLRM20, Mine Clearance", "ISMRM40, Saturation", "CLBAMicroBomb, Hit",
                 "CLBAMicroBomb, Miss" })
    void anAreaAttackOfItsOwnHandlerNamesWhatItBringsDown(String name, String kind) throws Exception {
        Coords at = new Coords(8, 8);
        building(at, 1, 0);
        startBoard();
        Coords aim = kind.equals("Miss") ? at.translated(0) : at;
        Entity shooter = name.equals("CLBAMicroBomb") ? add(new BattleArmor(), aim) : mek(new Coords(8, 12));
        int location = shooter instanceof Mek ? Mek.LOC_RIGHT_TORSO : BattleArmor.LOC_SQUAD;
        var weapon = (WeaponMounted) shooter.addEquipment(EquipmentType.get(name), location);
        var ammo = shooter.addEquipment(switch (kind) {
            case "Airburst" -> munition(weapon.getType(), AmmoType.Munitions.M_AIRBURST);
            case "Mine Clearance" -> munition(weapon.getType(), AmmoType.Munitions.M_MINE_CLEARANCE);
            case "Saturation" -> EquipmentType.get("ISMRM40 Ammo");
            default -> EquipmentType.get("BA-Micro Bomb Ammo");
        }, location);
        weapon.setLinked(ammo);
        var action = new WeaponAttackAction(shooter.getId(), Targetable.TYPE_HEX_CLEAR, HexTarget.locationToId(at(aim).hex()),
              shooter.getEquipmentNum(weapon));
        action.setAmmoId(shooter.getEquipmentNum(ammo));
        var toHit = kind.equals("Miss") ? new ToHitData(13, "always misses")
              : new ToHitData(TargetRoll.AUTOMATIC_SUCCESS, "test");
        try (var compute = mockStatic(Compute.class, CALLS_REAL_METHODS)) {
            compute.when(() -> Compute.scatter(any(), anyInt())).thenReturn(at);
            if (kind.equals("Saturation")) {
                manager.resolveAttack(new MRMSaturationHandler(toHit, action, game, manager), GamePhase.FIRING, new Vector<>());
            } else {
                resolve(weapon, toHit, action);
            }
        }
        assertEquals(List.of(List.of(at(at))), collapses());
        assertEquals(!kind.equals("Miss"), attacks().getFirst().hit());
    }

    /**
     * A capital laser bay's bombardment from orbit is a strike like a Game Master's: it names what it brings down. All
     * its lasers strike the hex they hit as one.
     */
    @Test
    void anOrbitalLaserBayNamesWhatItBringsDown() throws Exception {
        Coords at = new Coords(8, 3);
        building(at, 40, 0);
        startBoard();
        var ship = add(new Dropship(), new Coords(8, 12));
        var bay = (WeaponMounted) ship.addEquipment(EquipmentType.get(EquipmentTypeLookup.CAPITAL_LASER_BAY), Aero.LOC_NOSE);
        for (int laser = 0; laser < 2; laser++) {
            bay.addWeaponToBay((WeaponMounted) ship.addEquipment(EquipmentType.get("NL55"), Aero.LOC_NOSE));
        }
        var action = new ArtilleryAttackAction(ship.getId(), Targetable.TYPE_HEX_ARTILLERY, HexTarget.locationToId(at(at).hex()),
              ship.getEquipmentNum(bay), game);
        manager.resolveAttack(new CapitalLaserBayOrbitalBombardmentHandler(
              new ToHitData(TargetRoll.AUTOMATIC_SUCCESS, "test"), action, game, manager), GamePhase.OFFBOARD, new Vector<>());
        assertEquals(List.of(List.of(at(at))), detonations().stream().map(NuclearDetonation::collapses).toList());
    }

    private void building(Coords at, int cf, int exits) {
        Hex hex = hexes[at.getY() * WIDTH + at.getX()];
        hex.addTerrain(new Terrain(Terrains.BUILDING, 1, true, exits));
        hex.addTerrain(new Terrain(Terrains.BLDG_CF, cf));
        hex.addTerrain(new Terrain(Terrains.BLDG_ELEV, 2));
    }

    /** One building down the column {@code x} from the row {@code y}, with a construction factor for each hex. */
    private void column(int x, int y, int... factors) {
        for (int index = 0; index < factors.length; index++) {
            building(new Coords(x, y + index), factors[index], (index > 0 ? 1 : 0) | (index < factors.length - 1 ? 1 << 3 : 0));
        }
    }

    /** A lone Castle Brian on the board, with {@code cf} capital points left. */
    private void castle(Coords at, int cf) {
        building(at, cf, 0);
        Hex hex = hexes[at.getY() * WIDTH + at.getX()];
        hex.addTerrain(new Terrain(Terrains.BUILDING, 4, true, 0));
        hex.addTerrain(new Terrain(Terrains.BLDG_CLASS, IBuilding.CASTLE_BRIAN));
        startBoard();
        assertTrue(game.getBoard().getBuildingAt(at).usesCapitalScale());
    }

    private void startBoard() {
        var board = new Board();
        board.newData(WIDTH, WIDTH, hexes, null);
        game.setBoard(board);
    }

    private Mek mek(Coords at) {
        var mek = add(new BipedMek(), at);
        mek.autoSetInternal();
        return mek;
    }

    private <T extends Entity> T add(T unit, Coords at) {
        unit.setChassis("Test");
        unit.setModel(String.valueOf(game.getNextEntityId()));
        unit.setCrew(new Crew(CrewType.SINGLE));
        unit.setId(game.getNextEntityId());
        unit.setOwner(game.getPlayer(0));
        unit.setWeight(100);
        unit.setDeployed(true);
        unit.setPosition(at);
        game.addEntity(unit);
        return unit;
    }

    private static EquipmentType munition(WeaponType weapon, AmmoType.Munitions munition) {
        return AmmoType.getMunitionsFor(weapon.getAmmoType()).stream()
              .filter(ammo -> ammo.getRackSize() == weapon.getRackSize() && ammo.getMunitionType().contains(munition))
              .findFirst().orElseThrow();
    }

    /** Resolves the attack through the handler the weapon itself chooses. */
    private void resolve(WeaponMounted weapon, ToHitData toHit, WeaponAttackAction action) {
        manager.resolveAttack(((Weapon) weapon.getType()).getCorrectHandler(toHit, action, game, manager), GamePhase.FIRING,
              new Vector<>());
    }

    /** An off-board Long Tom's shell, about to land on {@code at}. */
    private void fire(Coords at) throws Exception {
        Mek gun = mek(null);
        gun.setOffBoard(10, OffBoardDirection.NORTH);
        gun.deployOffBoard(0);
        var weapon = (WeaponMounted) gun.addEquipment(EquipmentType.get("ISLongTom"), Mek.LOC_RIGHT_TORSO);
        weapon.setLinked(gun.addEquipment(EquipmentType.get("ISLongTomAmmo"), Mek.LOC_LEFT_TORSO));
        var action = new ArtilleryAttackAction(gun.getId(), Targetable.TYPE_HEX_ARTILLERY,
              HexTarget.locationToId(at(at).hex()), gun.getEquipmentNum(weapon), game);
        while (action.getTurnsTilHit() > 0) { action.decrementTurnsTilHit(); }
        game.addAttack(new ArtilleryWeaponDistantFireHandler(new ToHitData(TargetRoll.AUTOMATIC_SUCCESS, "test"), action,
              game, manager));
    }

    private static HexStructure at(Coords coords) { return new HexStructure(coords, 0, false); }

    private static HexStructure at(int x, int y) { return at(new Coords(x, y)); }

    /** A hex of the {@link #bridge}. */
    private static HexStructure span(int row) { return new HexStructure(new Coords(8, row), 0, true); }

    /** The rules bring down at the phase's end the hexes the attacks named, each named once. */
    private void assertPhaseEndBringsDownWhatWasNamed() {
        assertTrue(sent(PacketCommand.BLDG_COLLAPSE).isEmpty(), "The rules bring them down at the phase's end");
        manager.applyBuildingDamage();
        var named = collapses().stream().flatMap(List::stream).toList();
        var fallen = sent(PacketCommand.BLDG_COLLAPSE).stream().flatMap(packet -> ((Vector<?>) packet.getObject(0)).stream())
              .collect(Collectors.toSet());
        assertEquals(fallen, named.stream().map(HexStructure::coords).collect(Collectors.toSet()));
        assertEquals(named.size(), Set.copyOf(named).size(), "Each once");
    }

    private List<Packet> sent(PacketCommand command) {
        return packets.stream().filter(packet -> packet.command() == command).toList();
    }

    /** The attacks shown, in the order the client gets them. */
    private List<ResolvedAttack> attacks() {
        return sent(PacketCommand.ENTITY_ATTACK_RESOLVED).stream().map(packet -> (ResolvedAttack) packet.getObject(0))
              .filter(attack -> attack.kind() != ResolvedAttack.Kind.DEATH).toList();
    }

    /** What each attack shown names. */
    private List<List<HexStructure>> collapses() { return attacks().stream().map(ResolvedAttack::collapses).toList(); }

    /** The completions of the detonations shown. */
    private List<NuclearDetonation> detonations() {
        return sent(PacketCommand.NUCLEAR_DETONATION).stream().filter(packet -> Boolean.TRUE.equals(packet.getObject(1)))
              .map(packet -> (NuclearDetonation) packet.getObject(0)).toList();
    }
}
