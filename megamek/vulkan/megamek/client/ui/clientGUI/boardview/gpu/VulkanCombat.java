/* Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later */
package megamek.client.ui.clientGUI.boardview.gpu;

import static megamek.client.ui.clientGUI.boardview.gpu.VulkanSpirv.shader;
import static org.megamek.render.vulkan.VulkanEffects.Style.*;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import megamek.common.Configuration;
import megamek.common.weapons.handlers.AreaEffectHelper;
import megamek.logging.MMLogger;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.megamek.render.FloatArray;
import org.megamek.render.math.Color;
import org.megamek.render.math.Matrix4;
import org.megamek.render.math.Vector3;
import org.megamek.render.vulkan.VulkanDevice;
import org.megamek.render.vulkan.VulkanEffects;
import org.megamek.render.vulkan.VulkanTarget;
import org.megamek.render.vulkan.VulkanCloudField;
import org.megamek.render.vulkan.VulkanSmoke;
import org.megamek.render.vulkan.VulkanVolumes;

/** A session keeps the effect pipelines across terrain revisions. Poses come from the installed frame only. */
final class VulkanCombat implements GpuMissileEffects.Bodies, AutoCloseable {
    private static final MMLogger LOGGER = MMLogger.create(VulkanCombat.class);
    private VulkanEffects quads;
    private VulkanPlumes terrain;
    /** What the clouds of blasts are drawn from: nothing before {@link #loadClouds}. */
    private record Clouds(GpuBlastClouds played, VulkanSmoke smoke, java.nio.ByteBuffer soils) { }
    private Function<GpuBlastClouds.Recordings, Clouds> loader;
    private GpuBlastClouds.Recordings asked = GpuBlastClouds.Recordings.NONE;
    /** What has been asked for last, until a frame takes it. */
    private CompletableFuture<Clouds> loading;
    private VulkanSmoke smoke;
    private GpuBlastClouds clouds;
    private final float[] cloudData = new float[GpuBlastClouds.LIST + 4 * GpuBlastClouds.BOMBLETS];
    private final org.megamek.render.math.BoundingBox cloudBounds = new org.megamek.render.math.BoundingBox();
    private final java.awt.Rectangle cloudArea = new java.awt.Rectangle();
    private final VulkanCamera cloudCamera = new VulkanCamera();
    private int cloudCount;
    private boolean cloudsReady;
    /** New colours of the ground's dust, until a frame with clouds takes them to the card. */
    private java.nio.ByteBuffer soils;
    /** Whether the frame has nothing but the dust of earlier blasts, which a coarser look shows as well. */
    private boolean settledOnly;
    private static final int FINEST = 2;
    /** How finely the clouds are looked through: rays from top to bottom of the view, steps along each, and whether their small lumps are drawn. */
    private int rays = 720, steps = 96;
    private float fine = 1;
    private VulkanSceneryEffects scenery;
    private int sceneryCount, plumeCount;
    private GpuAttackEffects effects;
    private VulkanFalls falls;
    private Color light;
    private BoardAtmosphere.Lighting sun;
    private BoardAtmosphere.Settings atmosphere;
    private final Matrix4 pixelToWorld = new Matrix4();
    private final float[] glare = new float[10];
    private final Vector3 screen = new Vector3();
    private float[] volumes;
    int drawnVolumes;
    boolean showVolumes = true;
    boolean impactShake;
    private boolean active;
    private final FloatArray plain = new FloatArray(), large = new FloatArray();
    private VulkanEffects.Model missile, arrow;
    /** View > Unit Links: the C3 networks' arcs between the units, in the beam pass. */
    boolean unitLinks = true;
    private final GpuNetworkLinks network = new GpuNetworkLinks();
    private final GpuEffectBatch links = new GpuEffectBatch(GpuNetworkLinks.CAPACITY);
    private int linkCount;
    /** The TAGs that hit, held on their targets for semi-guided and homing rounds until the Firing phase ends. */
    private final GpuDesignators designators = new GpuDesignators();
    private int designationCount;
    /** The jump exhaust and the flamers' pilot flames, fed from the posed units. */
    private final GpuJumpJets jets = new GpuJumpJets();
    private final GpuPilotFlames pilots = new GpuPilotFlames();
    private int jetSmoke, jetQuads, pilotTongues, pilotQuads;
    private GpuEffectBatch spray;
    private float exposure;
    private float lastTime = Float.NaN;
    /** Illumination rounds' flares, their parachutes and their pools of light. */
    private final VulkanStarShells starShells = new VulkanStarShells();

    boolean install(VulkanDevice gpu, long cache, VulkanTarget target, VulkanVolumes field,
          VulkanScene.Revision revision, boolean dynamic) throws IOException {
        // The Classic tiles already depict burning and smoking terrain. Unit and attack effects stay live.
        boolean plumes = !revision.picking().classic()
              && revision.picking().scene().tiles().stream().anyMatch(tile -> tile.fireSmoke().present());
        boolean vents = revision.melt() != null || !revision.geysers().isEmpty() || !revision.spores().isEmpty();
        if (!plumes) { terrain = null; }
        scenery = null;
        falls = revision.falls().present() ? revision.falls() : null;
        if (!dynamic && !plumes && !vents) { return false; }
        if (quads == null) { quads = new VulkanEffects(gpu, field); }
        if (dynamic && !quads.modelsReady()) {
            // Prepare the simulation with its pipelines. The first blast can emit thousands of pieces at once.
            effects = new GpuAttackEffects();
            var vertex = shader("effect-quads.vert");
            var particles = shader("particles.frag");
            quads.prepareQuad(SMOKE, cache, target, vertex, particles);
            quads.prepareQuad(GLOW, cache, target, vertex, particles);
            quads.prepareQuad(PROJECTILE, cache, target, vertex, shader("projectiles.frag"));
            quads.prepareQuad(BEAM, cache, target, vertex, shader("beams.frag"));
            quads.prepareQuad(FLARE, cache, target, vertex, shader("starshell.frag"));
            quads.prepareModels(cache, target, shader("effect-model.vert"), shader("missile.frag"),
                  shader("explosion.vert"), shader("explosion.frag"));
            quads.prepareFlash(cache, target, shader("fov.vert"), shader("flash-cover.frag"));
        }
        if (dynamic) { starShells.prepare(gpu, cache, target); }
        var scene = revision.picking().scene();
        if (dynamic) { loader = wanted -> load(gpu, cache, target, field, scene, wanted); }
        if (dynamic && revision.water() != null && revision.water().hasField() && !quads.ready(SPLASH)) {
            quads.prepareQuad(SPLASH, cache, target, shader("effect-quads.vert"), shader("unit-splash.frag"));
        }
        if (plumes) { installTerrain(cache, target, revision.picking()); }
        if (vents) { scenery = new VulkanSceneryEffects(revision, quads, cache, target); }
        return true;
    }

    /**
     * Has the clouds ready beside the frames, for a blast that is on its way or the dust of an earlier one (VulkanPlayback). Many
     * games never see one: they read no file for it and make and draw nothing. A blast never waits for them; until they are
     * there it shows its flash, its light and the burnt ground. A strike after shells loads anew, with all recordings.
     */
    void loadClouds(GpuBlastClouds.Recordings wanted) {
        if (loader == null || wanted.compareTo(asked) <= 0) { return; }
        asked = wanted;
        var untaken = loading;
        loading = CompletableFuture.supplyAsync(() -> {
            close(untaken);
            return loader.apply(wanted);
        }, task -> Thread.ofPlatform().daemon().name("vulkan-blast-clouds").start(task));
    }

    private static void close(CompletableFuture<Clouds> untaken) {
        var made = untaken == null ? null : untaken.join();
        if (made != null) { made.smoke.close(); }
    }

    /** Whether a blast on this board has asked for its clouds. */
    boolean loadsClouds() { return asked != GpuBlastClouds.Recordings.NONE; }

    private static Clouds load(VulkanDevice gpu, long cache, VulkanTarget target, VulkanVolumes field, BoardScene scene, GpuBlastClouds.Recordings wanted) {
        long start = System.nanoTime();
        try {
            var played = new GpuBlastClouds(Configuration.dataDir().toPath().resolve("models/effects/blasts.bin"), wanted);
            var smoke = new VulkanSmoke(gpu, cache, target, field, FINEST,
                  new VulkanSmoke.Recording(played.layers, played.moments, played.blocks, played.flow),
                  shader("smoke-noise"), shader("smoke-fill"), shader("smoke-light"), shader("smoke-march"), shader("smoke-shade"),
                  shader("smoke-draw.vert"), shader("smoke-draw.frag"));
            played.blocks = played.flow = null;
            LOGGER.info("[BlastClouds] {} ready after {} ms", wanted, (System.nanoTime() - start) / 1_000_000);
            return new Clouds(played, smoke, played.soils(scene, 0));
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            LOGGER.warn(failure, "Could not load the clouds of blasts. They show without them.");
            return null;
        }
    }

    /** Only while no frame uses them. */
    void releaseClouds() {
        close(loading);
        if (smoke != null) { smoke.close(); }
        loading = null;
        asked = GpuBlastClouds.Recordings.NONE;
        smoke = null;
        clouds = null;
    }

    /** The clouds that shade the board; settled dust is too thin to. */
    int cloudCount() { return settledOnly ? 0 : cloudCount; }

    void quality(BoardSwitches.Preset preset) {
        boolean low = preset == BoardSwitches.Preset.LOW, medium = preset == BoardSwitches.Preset.MEDIUM;
        rays = low ? 270 : medium ? 430 : 720;
        steps = low ? 44 : medium ? 64 : 96;
        fine = low ? 0 : 1;
    }

    /** The blast clouds of this frame, collected with the other effects. The tactical and EID views leave out settled dust. */
    private void collectClouds(BoardScene scene, GpuGroundDamage ground, float windSeconds, boolean scenic) {
        cloudCount = 0;
        if (scene == null) { return; }
        if (loading != null && loading.isDone()) {
            var made = loading.join();
            loading = null;
            if (made != null) {
                if (smoke != null) { smoke.retire(); }
                clouds = made.played;
                smoke = made.smoke;
                soils = made.soils;
            }
        }
        if (smoke == null) { return; }
        clouds.settle(scene, atmosphere, windSeconds, effects::settled);
        ground.embers = clouds.embers();
        if (!showVolumes) { return; }
        var live = effects.clouds(scene, atmosphere);
        // What falls in a nuclear blast falls into the dust its front has raised.
        if (falls != null && !effects.nuclear()) { live.addAll(falls.clouds(atmosphere)); }
        // Where there are more than can be shown, a strike's come first and the oldest last.
        live.sort(Comparator.comparing(GpuBlastClouds.Cloud::flow).thenComparing(GpuBlastClouds.Cloud::seconds));
        settledOnly = live.isEmpty();
        if (settledOnly && !(scenic && clouds.dusty())) { return; }
        var changed = clouds.soils(scene, windSeconds);
        if (changed != null) { soils = changed; }
        cloudCount = clouds.pack(live, settledOnly ? List.of() : effects.lights(), scenic, sun, atmosphere, windSeconds, cloudData, cloudBounds);
    }

    /** Shape and light the clouds, and let them shade the board, before it is drawn. */
    void shade(VkCommandBuffer cmd, VulkanCloudField field, BoardClouds map) {
        smoke.prepare(cmd, cloudData, cloudCount, clouds.bomblets(), soils);
        soils = null;
        cloudsReady = true;
        float[] p = map.parameters;
        smoke.shade(cmd, field, new float[] { p[0], p[1], p[2], p[3], p[16] / p[18], p[17] / p[18], p[8] });
    }

    /** The clouds of the live blasts, before the flames and tracers in front of them. */
    private void drawClouds(VkCommandBuffer cmd, VulkanTarget target, BoardCamera camera, float[] projection) {
        if (cloudCount == 0) { return; }
        VulkanCamera.pixelToWorld(pixelToWorld, projection, target.width(), target.height());
        System.arraycopy(pixelToWorld.val, 0, cloudData, 0, 16);
        // Without a light to cast shadows nothing has needed them yet. The march reads the camera from the same record.
        if (cloudsReady) { smoke.camera(cmd, cloudData); }
        else { smoke.prepare(cmd, cloudData, cloudCount, clouds.bomblets(), soils); soils = null; }
        cloudsReady = false;
        cloudCamera.project(camera.camera, cloudBounds, target.width(), target.height(), 4, cloudArea);
        // Clouds that cover little of the view are looked through more finely for the same number of rays.
        float block = target.height() / (float) rays * (settledOnly ? 2 : 1);
        block = Math.min(block, (float) Math.ceil(Math.sqrt(cloudArea.width * (float) cloudArea.height / (.45f * rays * rays))));
        smoke.draw(cmd, target, cloudData, cloudArea.x, cloudArea.y, cloudArea.x + cloudArea.width, cloudArea.y + cloudArea.height,
              Math.max(FINEST, Math.round(block)), steps, fine, settledOnly ? 2 : 3);
    }

    /** The session shows no board. */
    void clearTerrain() {
        releaseClouds();
        terrain = null;
        scenery = null;
        falls = null;
    }

    void clearBoardEffects() {
        jets.clear();
        starShells.clear();
        lastTime = Float.NaN;
    }

    void installTerrain(long cache, VulkanTarget target, VulkanScene.Picking picking) throws IOException {
        if (!quads.terrainReady()) {
            quads.prepareTerrain(cache, target, shader("terrain-effects.vert"), shader("terrain-effects.frag"),
                  shader("plume-spread.vert"), shader("plume-ground.frag"), shader("plume-spread.frag"), shader("plume-finish.frag"));
        }
        if (terrain == null) { terrain = new VulkanPlumes(); }
        try (var ignored = TerrainSettings.use(picking.settings())) {
            terrain.install(picking);
        }
        if (sun != null) { terrain.lighting(sun); }
    }

    void advanceTerrain(float delta, float windSeconds) {
        if (terrain != null) { terrain.advance(atmosphere.effects(), delta, windSeconds); }
    }

    void atmosphere(BoardAtmosphere.Settings settings, BoardAtmosphere.Lighting sun, float exposure) {
        atmosphere = settings;
        this.exposure = exposure;
        // Jump smoke and pilot flames share the attack lighting.
        light = GpuAtmosphere.sceneParticleLight(sun);
        this.sun = sun;
        if (scenery != null) { scenery.lighting(sun, exposure, settings); }
        if (terrain != null) { terrain.lighting(sun); }
        if (effects != null) {
            effects.setSmokeLight(light);
            effects.setLightDirection(sun.direction());
            effects.setFuelAirStrength(AreaEffectHelper.fuelAirStrength(atmosphere.pressure(), false));
        }
    }

    void advance(float seconds, boolean reset, List<BoardScene.Detonation> detonations,
          boolean skipped, VulkanDamage ground) {
        if (effects == null) { return; }
        if (reset) {
            effects.update(List.of(), List.of(), Map.of());
            effects.clearArtilleryBlasts();
            active = false;
        }
        if (seconds > 0) { effects.advance(seconds); }
        if (!detonations.isEmpty()) {
            for (var detonation : detonations) { effects.detonate(detonation.result()); }
            if (skipped) {
                if (ground.acceptsImpacts()) { effects.artilleryScorches(ground.scorches, atmosphere); }
                effects.clearArtilleryBlasts();
            }
        }
    }

    boolean shake(BoardProjectionCamera camera, VulkanUnits units) {
        if (!impactShake || effects == null) { return false; }
        var attacks = units.attacks();
        if (attacks.isEmpty() && effects.artilleryBlastCount() == 0) { return false; }
        return effects.shake(camera, attacks);
    }

    int shocks(float[] parameters) {
        return effects == null || effects.artilleryBlastCount() == 0 ? 0 : effects.shocks(parameters);
    }

    List<GpuLavaLighting.Source> lights() {
        return active ? effects.lights() : List.of();
    }

    /** Whether something shoots, explodes or burns in this view. */
    boolean fire() { return plumeCount > 0 && terrain.flames || !lights().isEmpty(); }

    GpuArtilleryBlast.Flash flash() {
        return effects == null ? GpuArtilleryBlast.Flash.NONE : effects.nuclearFlash();
    }

    /** Resolve contacts against the current poses before drawing any ground, including completed-only frames. */
    void collect(BoardCamera camera, VulkanUnits units, VulkanDamage ground, float windSeconds, float magmaSeconds,
          BoardWind.Motion wind) {
        sceneryCount = scenery == null || wind == null ? 0
              : scenery.collect(camera.camera, windSeconds, magmaSeconds, wind.trail());
        plain.clear();
        large.clear();
        drawnVolumes = 0;
        // A still capture may render a newly installed field without ever advancing the board clock.
        advanceTerrain(0, windSeconds);
        // EID and tactical views suppress animated scenery but still need unit effects and ground impacts.
        plumeCount = terrain == null || wind == null ? 0 : terrain.pack(camera.camera);
        var status = units.status();
        linkCount = unitLinks && status != null && quads != null && quads.ready(BEAM)
              ? network.collect(links, camera.camera, status,
                    (id, at) -> GpuNetworkLinks.anchor(units.posed(id), at), windSeconds) : 0;
        var scene = units.scene();
        designationCount = scene != null && quads != null && quads.ready(BEAM)
              ? designators.collect(camera.camera, scene.designations(), windSeconds) : 0;
        if (effects != null) { collectAttacks(camera, units, ground, windSeconds); }
        collectClouds(scene, ground.ground, windSeconds, wind != null);
        spray = null;
        if (scene != null && quads != null && quads.modelsReady()) {
            float elapsed = Float.isNaN(lastTime) ? 0 : Math.max(0, windSeconds - lastTime);
            lastTime = windSeconds;
            VulkanSplashes splashes = units.wake == null ? null : units.wake.splashes;
            if (splashes != null) {
                splashes.begin(camera.camera, atmosphere, wind != null);
                spray = splashes.spray;
            }
            units.effects(jets, pilots, splashes, elapsed);
            jetSmoke = jets.collect(camera.camera);
            jetQuads = jets.quads();
            pilotTongues = pilots.collect(camera.camera);
            pilotQuads = pilots.quads();
            // A round can open in the same frame that publishes its flare.
            if (starShells.visible() || !scene.starShells().isEmpty()) {
                starShells.collect(scene, effects.starShellOpenings(), elapsed,
                      camera.camera, sun.daylight());
            }
        }
    }

    private void collectAttacks(BoardCamera camera, VulkanUnits units, VulkanDamage ground, float windSeconds) {
        var attacks = units.attacks();
        var completed = units.takeCompletedAttacks();
        var casualties = units.casualties();
        if (attacks.isEmpty() && completed.isEmpty() && casualties.isEmpty()
              && effects.artilleryBlastCount() == 0) {
            if (active) {
                effects.update(List.of(), List.of(), Map.of());
                effects.clearArtilleryBlasts();
                active = false;
            }
            return;
        }
        active = true;
        effects.setWind(atmosphere.effects(), windSeconds);
        effects.update(attacks, completed, units.combatInstances());
        if (ground.acceptsImpacts() && (!attacks.isEmpty() || !completed.isEmpty())) {
            effects.groundImpacts(completed, ground.impacts);
        }
        effects.collect(camera.camera, this, casualties);
        if (effects.artilleryBlastCount() == 0) { return; }
        if (ground.acceptsImpacts()) {
            effects.artilleryGroundMarks(ground.impacts);
            effects.artilleryScorches(ground.scorches, atmosphere);
        }
    }

    int draw(VkCommandBuffer cmd, VulkanTarget target, BoardCamera camera, float[] projection) {
        if (!starShells.visible()) { return effects(cmd, target, camera, projection, 0); }
        // The flares light the opaque scene before smoke and fire are drawn over it.
        int calls = starShells.drawPools(cmd, target, projection);
        calls += effects(cmd, target, camera, projection, starShells.flareQuads());
        // The parachutes cover the glow behind them.
        return calls + starShells.drawCanopies(cmd, target, projection);
    }

    private int effects(VkCommandBuffer cmd, VulkanTarget target, BoardCamera camera, float[] projection, int flares) {
        drawClouds(cmd, target, camera, projection);
        int droplets = spray == null ? 0 : spray.size();
        if (plumeCount == 0 && quads != null) { quads.rest(); }
        if (!active && plumeCount == 0 && sceneryCount == 0
              && linkCount + designationCount + jetQuads + pilotQuads + flares + droplets == 0) {
            return 0;
        }
        if (active && showVolumes && effects.explosionCount() != 0) {
            if (volumes == null) { volumes = new float[GpuExplosionEffects.CAPACITY * GpuExplosionEffects.STRIDE]; }
            drawnVolumes = effects.explosions().pack(camera.camera, volumes);
        }
        if (plumeCount + drawnVolumes > 0) {
            VulkanCamera.pixelToWorld(pixelToWorld, projection, target.width(), target.height());
        }
        int count = plumeCount + drawnVolumes + sceneryCount + linkCount + designationCount + jetQuads + pilotQuads
              + flares + droplets;
        if (active) {
            count += effects.exhaust().size() + effects.flames().size() + effects.projectiles().size() + effects.beams().size();
        }
        GpuAtmosphere.projectFlash(camera.camera, flash(), screen, glare, 0);
        if (count == 0 && models() == 0 && glare[0] == 0) { return 0; }
        try (var pass = quads.begin(cmd, target, count, models(), projection)) {
            int calls = pass.draw(missile, plain.items, plain.size / 12);
            calls += pass.draw(arrow, large.items, large.size / 12);
            if (plumeCount > 0) {
                terrain.findAreas(camera.camera, target.width(), target.height());
                calls += pass.drawTerrain(terrain.instances, plumeCount, pixelToWorld.val, terrain.areas.copies, terrain.areas.count,
                      terrain.small);
            }
            if (sceneryCount > 0) { calls += scenery.draw(pass); }
            if (droplets > 0) {
                pass.light(light.r * exposure, light.g * exposure, light.b * exposure);
                calls += pass.draw(SPLASH, spray.vertices(), 0, droplets);
            }
            if (linkCount > 0) { calls += pass.draw(BEAM, links.vertices(), 0, linkCount); }
            if (designationCount > 0) { calls += pass.draw(BEAM, designators.vertices(), 0, designationCount); }
            if (jetQuads + pilotQuads > 0) {
                // Smoke and tongues blend over the scene; flames and the pilots' blue cores add their light.
                pass.light(light.r, light.g, light.b);
                calls += pass.draw(SMOKE, jets.vertices(), 0, jetSmoke);
                calls += pass.draw(GLOW, jets.vertices(), jetSmoke, jetQuads - jetSmoke);
                calls += pass.draw(SMOKE, pilots.vertices(), 0, pilotTongues);
                calls += pass.draw(GLOW, pilots.vertices(), pilotTongues, pilotQuads - pilotTongues);
            }
            if (flares > 0) { calls += starShells.drawFlares(pass); }
            if (active) { calls += drawAttacks(pass); }
            if (glare[0] == 0) { return calls; }
            glare[8] = target.width();
            glare[9] = target.height();
            return calls + pass.drawFlash(glare);
        }
    }

    private int drawAttacks(VulkanEffects.Pass pass) {
        var exhaust = effects.exhaust();
        var flames = effects.flames();
        var shots = effects.projectiles();
        var beams = effects.beams();
        int smoke = effects.smokeCount();
        if (exhaust.size() != 0 || flames.size() != 0) { pass.light(light.r, light.g, light.b); }
        int calls = pass.draw(SMOKE, exhaust.vertices(), 0, smoke);
        calls += pass.draw(GLOW, exhaust.vertices(), smoke, exhaust.size() - smoke);
        if (drawnVolumes > 0) {
            calls += pass.drawVolumes(volumes, drawnVolumes, pixelToWorld.val);
            if (flames.size() != 0) { pass.light(light.r, light.g, light.b); }
        }
        calls += pass.draw(SMOKE, flames.vertices(), 0, flames.size());
        calls += pass.draw(PROJECTILE, shots.vertices(), 0, shots.size());
        return calls + pass.draw(BEAM, beams.vertices(), 0, beams.size());
    }

    int models() { return (plain.size + large.size) / 12; }

    @Override
    public void add(Vector3 center, Vector3 side, Vector3 forward, Vector3 up, boolean arrowIV) {
        var bodies = effects.missiles();
        if (arrowIV && arrow == null) {
            var vertices = bodies.template(true);
            if (vertices.length > 0) { arrow = quads.new Model(vertices); }
        }
        boolean special = arrowIV && arrow != null;
        if (!special && missile == null) { missile = quads.new Model(bodies.template(false)); }
        var rows = special ? large : plain;
        float scale = GpuMissileEffects.scale(special);
        rows.add(side.x * scale, forward.x * scale, up.x * scale, center.x);
        rows.add(side.y * scale, forward.y * scale, up.y * scale, center.y);
        rows.add(side.z * scale, forward.z * scale, up.z * scale, center.z);
    }

    @Override
    public void close() {
        if (arrow != null) { arrow.close(); }
        if (missile != null) { missile.close(); }
        starShells.close();
        if (quads != null) { quads.close(); }
        releaseClouds();
    }
}
