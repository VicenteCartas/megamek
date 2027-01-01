# Terrain fire and smoke

[Docs index](README.md) · [Complete class responsibilities](gpu-code-map.md)

## What does what

| Owner | Responsibility |
| --- | --- |
| `BoardFireSmoke / GpuBoardSource / GpuMapSource` | Capture existing fire terrain and smoke facts into immutable scene data. |
| `BoardPlumes` | Maintain emitters, wind response, culling, sorting and projected detail for both renderers. |
| `GpuTerrainEffects / GpuEffectDepth` | Draw the OpenGL layer against a depth copy shared with combat effects. |
| `VulkanPlumes / VulkanCombat` | Pack the same volumes into the Vulkan effects stream. |
| `VulkanEffects.drawTerrain` | March them at every fourth pixel, then every second, then all, each time only where the pixels marched before disagree. |
| `terrain-effects.vert / terrain-effects.frag` | Bound and integrate persistent terrain volumes, including density, flame and smoke light. |
| `terrain-effects-composite.frag` | Upsample and composite the half-resolution OpenGL result against scene depth. |
| `plume-ground.frag / plume-spread.vert / plume-spread.frag / plume-finish.frag` | Take the scene's colours to where the Vulkan march starts, spread its result, take it back. |

Persistent fire and smoke use a volumetric shader in the GPU board view. They retain the original ground below them.

## Map data and ownership

Maps store fire and smoke alongside other terrain entries and an optional theme.
For example, `pavement:1;smoke:1` retains pavement beneath smoke, while
`woods:2;fire:1;foliage_elev:2` supplies burning two-level woods.

`BoardFeatures.surface()` remains the single material classification: explicit terrain and the theme select grass, dirt,
sand, rock, concrete or snow. Grass is the default for an otherwise unclassified clear hex; the format does not always
specify a literal ground material. Fire and smoke do not replace this classification.

`GpuBoardSource` captures the existing `FIRE` and `SMOKE` levels into immutable `BoardFireSmoke` data in each scene tile.
Tactical repainting, visible-area changes and playback checkpoints preserve those fields. Removing an effect from the
game removes its render source. The GL thread never reads or changes `Hex`, smoke clouds, fire spread, LOS or damage rules.

Normal and all three inferno fire types are retained. Light/heavy and laser-inhibiting light/heavy smoke have distinct
density, with separate palettes for laser-inhibiting, green and chaff smoke. These are visual choices, not new game rules.

## Rendering

Each affected hex contributes one volume rooted on the `BoardSurface` triangle sampler or water surface. Burning
trees and buildings add their height to the flame and smoke limits. In calm air flames can extend three levels
above the fuel (3.75 for inferno). Smoke can rise eight levels. The next board snapshot removes extinguished sources.

- Patches of fuel feed rising tongues that curl and break apart. Hot cores emit pale yellow light and cooler
  edges glow orange. The shader adds a flickering warm reflection at the first opaque surface inside the fire.
  Smoke between that surface and the camera attenuates the reflection.
- Soot develops as the flame cools, leaving the base visible from overhead. Standalone smoke fills the space
  between neighboring sources near the ground. Both spread from a radius of 0.6 hex widths to 2.4 times that
  radius. Density falls off quadratically with height. Turbulence opens gaps between the billows, and short
  samples toward the sun shade their folds. Overlapping volumes accumulate optical depth.
- `BoardPlumes.Motion` samples the same gust and travel bearing as vegetation. Flames turn quickly and lose
  vertical reach as the wind strengthens. Older smoke travels farther and changes direction more slowly.
  The offsets for the moving noise accumulate on the playback clock, so changing the wind preserves motion
  and pausing freezes both the shape and the detail.
- At height `h` and normalized height `z`, the horizontal displacement is `h * mix(wind, drift, z)`. The
  fuel stays in place. The widening proxy follows the upper drift, with a margin of one quarter of the
  height times the difference between the two slopes on each axis. This covers the largest bend at mid-height
  even when the wind reverses. Smoke can blow over a clear hex without creating a source there.
- Both orthographic and perspective cameras reconstruct rays from the actual inverse projection, clipped at the near
  plane, far plane and opaque scene depth. This also supports a camera inside the volume.
- Premultiplied alpha lets smoke darken the background and fire emit light. Depth-aware upsampling preserves foreground
  silhouettes in OpenGL. Vulkan marches every pixel in full whose neighbours differ, so flames, units and trees keep their
  edges ([how](gpu-board-performance.md#fires-and-smoke-march-only-the-pixels-that-need-it-2026-12-29)). The pass runs
  before the board atmosphere composite and tactical overlays.
- The atmosphere composite continuously replaces uncovered sky color and grades partial coverage. Faint smoke against
  the sky therefore fades cleanly instead of switching the entire pixel to the opaque-scene sky color.

The existing unit-outline pass also uses this frame's clipped effect opacity. Dense smoke/flame can trigger the same
team-colored outline and faint fill as a terrain obstruction, at the outline's one strength. Only units/contacts already eligible for the normal outline capture are considered; this adds no visibility rules
or hidden-unit models. A depth-matched opacity sample prevents smoky background beside a thin limb from falsely
outlining a foreground unit. Removing or culling every effect exposes no stale mask, and no extra unit geometry capture
or full-resolution effect buffer is added in OpenGL. Vulkan writes the opacity beside the colour at the scene's resolution.

`GpuEffectDepth` provides one lazy depth copy shared with combat explosion volumes in a production frame. The copy is
safe to sample while drawing into the scene framebuffer. A frame without visible volumes does not allocate or copy depth.
Resources are disposed with the board view; target resizing recreates only the affected textures/framebuffer.

## Three LOD levels

Selection reuses the existing three-level board-prop size thresholds and 10% hysteresis (`TreeLod.level`), in framebuffer
pixels. The same volume shape, wind, type and optical-density integration remain at every level; effects are not deleted
at a distance.

| Level | Nominal projected diameter | Maximum ray samples | Detail |
|---|---:|---:|---|
| `lod0` | 80 px and above | 80 | Variable spacing and two sun samples |
| `lod1` | 24–80 px | 18 | Coarser integration and one sun sample |
| `lod2` | Below 24 px | 9 | Coarse integration and local density shading |

All levels evaluate the same density and flame fields. The projected core diameter excludes the soft joining
margin. Sampling planes stay aligned to the source so a sloping floor or an oblique view doesn't introduce
bands across the fire. Smaller projections and smoke-only sources use wider spacing. Rays that cut through
windblown flames at a steep angle take shorter steps to resolve the thin tongues.

Volumes outside the frustum are skipped before GL resource preparation. Visible volumes are sorted back to front and
uploaded in batches of up to 256, with one final composite draw. There is no hard source limit that would silently hide
hazardous hexes. A small periodic two-channel noise lookup replaces repeated arithmetic noise evaluation; opacity can
terminate a ray early. There is no per-particle simulation or per-frame mesh construction/allocation.

## Clouds of strikes, shells, destroyed units and collapses

These are volumes of their own and share nothing with the flames' and smoke hexes' puffs. `data/models/effects/blasts.bin`
holds recorded flows (a rising cloud with its stem, a dust front, thrown earth, a shell's burst, two units that blow up, a low and a tall building that
come down, burning fuel), made offline; the
card moves them on between two recorded moments. The dozens of small bursts of a cluster round are too many for that: each cell of
their carpet is worked out from where the bomblets came down (`CARPET`). Each frame `VulkanSmoke` works out the shape of each cloud
in a small grid (`smoke-fill`), the sun and sky that reach into it (`smoke-light`), its shadow in the weather's map of sunlight
(`smoke-shade`) and one ray for each block of pixels (`smoke-march`). `smoke-draw.frag` spreads the rays over the pixels without crossing edges of what
stands there. `GpuBlastClouds` decides from the blast's clock which clouds there are; the quality preset sets the number of
rays and steps, not the look.

A destroyed unit burns as one of two recorded wrecks, turned by its seed, about the middle of its hull and as large as the unit is
drawn. The flash covers the unit, which is gone a moment later (`Casualty.body()`) while its marker fades as before; the smoke can be
seen through after some three seconds and has gone after six (`GpuArtilleryBlast.wreck`). Ammunition that goes off in a unit which fights on is
the same at a fraction of the size, faster and shorter. What comes down raises dust of its own material: `VulkanFalls.clouds()`
plays the recording of a low or a tall building at the size of what fell (a tower's dust is dark and thin until its walls are
down, that of a bridge comes with the break), one for neighbours that fall together and never more
than `FallForm.MAX_CLOUDS`, and spray where it falls into water. Without air a fire is out at once and no dust rises; inside a
nuclear blast nothing is added to its own. Up to eight clouds are drawn at once: strikes first, then the youngest. Ordinary hits
of missiles, shells and lasers keep the small volumes of `GpuExplosionEffects`.

A game in which nothing is shot at reads no file and makes no image, buffer or pipeline for them. `VulkanPlayback` asks for the
clouds (`VulkanCombat.loadClouds`) as soon as a changed board brings an attack, a strike or a collapse to be played, or the marker of one that is announced
(`ARTILLERY_INCOMING`, `NUKE_INCOMING`, `ORBITAL_INCOMING`) or has happened (`BLAST_DUST`: a loaded game, a reconnect).
`GpuBlastClouds.Recordings` says which recordings it needs: any attack the small ones from thrown earth to
collapses, nuclear and orbital strikes, burning fuel and the large Cruise Missiles all of them. They are then made on a thread of their
own and stay until the window shows no board; if more are needed later, the whole set is made anew beside the first and takes its
place. A blast never waits for them: until they are there it shows its flash, its light, the flying pieces and the mark on the
ground, and the cloud joins at the age it has by then. Without `blasts.bin` it stays at that.

The dust that stays is a picture, not a rule. The server marks ground zero with a `BLAST` special hex (`dust=REACH`), which is
saved and sent like every marker and ages with the rounds; `BoardMarker.BLAST_DUST` hands its reach and age to the view. It hangs
low in drifting banks with clear air between them, dense only over the crater, and is gone after two to four rounds. Rain and
snow, thin air and vacuum shorten or replace it. It never covers a level step, a unit or a hex line, and it is no smoke hex.

## Limits

The game alone moves or spreads terrain hazards. The renderer samples source height at the hex centre and clips
the volume against opaque geometry. The wind model approximates rising flow without simulating fluid dynamics
or collisions with terrain. Firelight is local to the volume and smoke casts no scene shadows. Intersecting
transparent volumes use centre-depth sorting. Fine detail is reduced at distance.
