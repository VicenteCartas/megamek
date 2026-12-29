/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.server.totalWarfare;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Vector;
import java.util.stream.Collectors;

import megamek.common.Player;
import megamek.common.ResolvedAttack;
import megamek.common.board.Board;
import megamek.common.board.BoardLocation;
import megamek.common.board.Coords;
import megamek.common.equipment.EquipmentType;
import megamek.common.equipment.EquipmentTypeLookup;
import megamek.common.exceptions.LocationFullException;
import megamek.common.game.Game;
import megamek.common.moves.MovePath;
import megamek.common.enums.GamePhase;
import megamek.common.enums.MoveStepType;
import megamek.common.net.enums.PacketCommand;
import megamek.common.net.packets.Packet;
import megamek.common.options.GameOptions;
import megamek.common.units.AeroSpaceFighter;
import megamek.common.units.BipedMek;
import megamek.common.units.BuildingTarget;
import megamek.common.units.ConvInfantry;
import megamek.common.units.Entity;
import megamek.common.units.EntityMovementMode;
import megamek.common.units.IBuilding;
import megamek.common.units.Infantry;
import megamek.common.units.Mek;
import megamek.common.units.ProtoMek;
import megamek.common.units.Tank;
import megamek.common.units.VTOL;
import megamek.common.weapons.handlers.AttackHandler;

/** A game on a board with bridge decks over buildings, and units that never break, for the rules of what is over and under a deck. */
class DeckGame {
    private static class LocalManager extends TWGameManager {
        private final List<Packet> packets = new ArrayList<>();

        @Override public void send(Packet packet) { }
        @Override public void send(int id, Packet packet) { packets.add(packet); }
    }

    final TWGameManager manager = spy(new LocalManager());
    final Game game = manager.getGame();
    final Board board;
    private int ids = 10;

    DeckGame(Board board) {
        this.board = board;
        game.setOptions(new GameOptions());
        doNothing().when(manager).entityUpdate(anyInt());
        doNothing().when(manager).sendChangedHex(any(Coords.class), anyInt());
        doNothing().when(manager).sendChangedBuildings(any());
        game.setBoard(board);
        game.addPlayer(0, new Player(0, "Decks"));
    }

    Player enemy() {
        Player enemy = new Player(1, "Enemy"); enemy.setTeam(2);
        game.getPlayer(0).setTeam(1); game.addPlayer(1, enemy);
        return enemy;
    }

    BipedMek mek(Coords position, int elevation) {
        BipedMek mek = unit(new BipedMek(), 50, position, elevation);
        mek.setOriginalWalkMP(6);
        // A Mek's jump MP are its jump jets.
        for (int jet = 0; jet < 6; jet++) { mount(mek, EquipmentTypeLookup.JUMP_JET, jet % 2 == 0 ? Mek.LOC_LEFT_TORSO : Mek.LOC_RIGHT_TORSO); }
        return mek;
    }

    static void mount(Entity unit, String equipment, int location) {
        try {
            unit.addEquipment(EquipmentType.get(equipment), location);
        } catch (LocationFullException full) {
            throw new IllegalStateException(full);
        }
    }

    Tank tank(Coords position, int elevation) {
        Tank tank = unit(new Tank(), 50, position, elevation);
        tank.setMovementMode(EntityMovementMode.TRACKED);
        tank.setOriginalWalkMP(6);
        return tank;
    }

    VTOL vtol(Coords position, int elevation) {
        VTOL vtol = unit(new VTOL(), 20, position, elevation);
        vtol.setMovementMode(EntityMovementMode.VTOL);
        vtol.setOriginalWalkMP(10);
        return vtol;
    }

    Infantry infantry(Coords position, int elevation) {
        Infantry infantry = unit(new ConvInfantry(), 5, position, elevation);
        infantry.setMovementMode(EntityMovementMode.INF_JUMP);
        infantry.setOriginalWalkMP(1);
        infantry.setOriginalJumpMP(3);
        return infantry;
    }

    ProtoMek protoMek(Coords position, int elevation) { return unit(new ProtoMek(), 5, position, elevation); }

    AeroSpaceFighter fighter(Coords position) {
        AeroSpaceFighter fighter = unit(new AeroSpaceFighter(), 50, position, 0);
        fighter.setVSTOL(true);
        return fighter;
    }

    /** A hovering WiGE vehicle: one level above what is beneath it. */
    Tank wige(Coords position, int elevation) {
        Tank wige = tank(position, elevation);
        wige.setMovementMode(EntityMovementMode.WIGE);
        return wige;
    }

    private <T extends Entity> T unit(T unit, int weight, Coords position, int elevation) {
        unit.setId(ids++);
        unit.setOwner(game.getPlayer(0));
        unit.setChassis("Unit " + unit.getId());
        unit.setWeight(weight);
        for (int location = 0; location < unit.locations(); location++) {
            unit.initializeInternal(100, location);
            unit.initializeArmor(1000, location);
        }
        game.addEntity(unit);
        unit.setDeployed(true);
        unit.setPosition(position);
        unit.setElevation(elevation);
        doReturn(new Vector<>()).when(manager).damageEntity(eq(unit), any(), anyInt());
        return unit;
    }

    /** The hexes that a shot of the unit names as falling with it, when it leaves the structure without CF in that hex. */
    Set<Coords> namedByShot(Entity shooter, IBuilding structure, Coords at) {
        var packets = ((LocalManager) manager).packets; packets.clear();
        var handler = mock(AttackHandler.class);
        when(handler.handle(any(), any())).thenAnswer(call -> {
            manager.sendAttackAnimation(shooter, new BuildingTarget(at, board, false), ResolvedAttack.Kind.SHOT, -1, Entity.LOC_NONE, true);
            manager.damageCF(structure, 0, at, 0);
            return false;
        });
        manager.resolveAttack(handler, GamePhase.FIRING, new Vector<>());
        return packets.stream().filter(packet -> packet.command() == PacketCommand.ENTITY_ATTACK_RESOLVED)
              .flatMap(packet -> ((ResolvedAttack) packet.getObject(0)).collapses().stream()).map(BoardLocation::coords).collect(Collectors.toSet());
    }

    /** The unit's path, facing the direction from the start. */
    MovePath path(Entity unit, int facing, MoveStepType... steps) {
        unit.setFacing(facing);
        MovePath path = new MovePath(game, unit);
        for (MoveStepType step : steps) { path.addStep(step); }
        return path;
    }
}
