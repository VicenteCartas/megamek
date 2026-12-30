# Water, shores and flow

Water consists of solid bank/bed geometry, a transparent surface, and effects at
falls or moving units. The board supplies liquid type, elevation and depth;
the renderer derives appearance and currents from those facts.

## Where to change what

All Java classes below are in `client/ui/clientGUI/boardview/gpu`.

| Owner | Responsibility |
| --- | --- |
| `BoardLiquid` | Captures liquid family, theme and appearance from a rules hex. |
| `BoardSurface` | Constructs the shore, bed, sloping streams and boundaries used by rendering and support queries. |
| `BoardRelief` | Supplies the adjoining land/cliff geometry and shared corner positions. |
| `BoardRiver`, `BoardFlow` | Derive connected stream paths and continuous visual current directions. |
| `WaterField` | Packs depth, shore distance and current on a shared lattice and locates the lines where water breaks. |
| `GpuWaterfall` | Builds falling sheets, their receiving-pool contacts and spray geometry. |
| `GpuOcean` | Evolves the shared wind-wave cascades on the GPU. |
| `GpuWaterWaves` | Samples pools and descents on a world-aligned lattice by LOD, preserving the canonical bed and picking surface. |
| `GpuWaterExposure` | Derives a coarse directional wind-fetch map; water running off the board edge continues beyond it. |
| `VulkanWater` | Assembles the field atlas, indexed water meshes, falling sheets and spray instances. |
| `GpuWaders`, `VulkanWake`, `VulkanSplashes` | Add posed-unit water contacts, wakes and entry spray. |

Change a bank silhouette in `BoardSurface`/`BoardRelief`; change color,
transparency or foam in the water shaders. Changing shader depth cannot fix
incorrect bed geometry. [Ice](gpu-ice.md) and [magma](gpu-magma.md) have separate
material and visibility contracts.

## Shore and bed geometry

The nominal water level follows the hex elevation with a small rendering
clearance. Positive game depth lowers the bed by that many terrain levels;
zero-depth water has a shallow visual recess. The center's depth anchor remains
fixed when shaping a bank.

`BoardSurface.shore` derives a continuous boundary from nearby land, connected
water and hard construction. Its `SHORE_*`, `BEACH`, `HUG` and `PLUNGE_POOL`
constants control boundary shape and bank profile. Shared mouths and corner
positions must agree between neighboring hexes, including across chunks. Shore
queries can depend on the second ring of neighbors: an edit must invalidate
those dependents as well as the changed hex.

Corner displacement searches outward from the corner's own wet/dry state. A
search starting at the far end can select the opposite concrete bank across a
narrow channel and extend a natural peninsula into the water. At natural-bank
joins with fixed cliff/quay endpoints, shoreline corrections taper within the
actual relief boundary. That boundary is built once and reused for the top;
using only the moved hex corners can fold the bank beneath adjacent grass.
These corrections keep the existing shore samples and material/shader paths.

Water standing above paving keeps a vertical concrete wall on that edge, from the paving up to its level
(`BoardRelief.canal`). A body of water that stands above paving in every hex, its land paving, is a canal
(`BoardRelief.canalHex`, at most 64 hexes): a channel of one width inside concrete shoulders at the hex's level
(`BoardSurface.canalField`). Each point belongs to the spoke from the centre to a mouth's middle nearest it in bearing
and lies in that spoke's straight strip, so strips meet in mitred corners and the next canal meets a mouth at the same
width; with no mouth it is a hexagonal basin. The lining falls steeply to a level floor (`canalBed`), cast concrete like
the shoulders (`BoardRelief.lining`), the water a little below the shoulders. Where a deck's road comes down, the ramp's
footprint is cut straight into the concrete (`cutRamps`, `openRamps`): ground and water inside it give way to a floor
under the ramp, upright faces join it to the shoulder or, where a bend's channel reaches under the ramp's block, to the
lining. Water level with paving keeps its quays.

Mouth tangent corrections retain ordinary bends through two bank widths, then
smoothly limit the excess to one more width. An almost radial mouth tangent can
otherwise extend a long pointed shelf into the channel below a raised bank.
The bounded correction leaves shared mouth endpoints intact and reuses the
existing radial trace and samples for the bank, bed, water and picking.

At a level built bridge landing, road clearance lets the natural bank recede
inland; the existing bridge footing extends onto that bank. Pinning the road's
upper rim to the hex edge instead creates a thin grassy overhang beneath the
deck. The exception is limited to the connected landing corridor at or below
deck height. Other roads, higher cliffs, tunnels, natural bridges and unequal
height approaches retain their clearance. Approach classification is cached
while preparing the mesh and adds no rendering pass or shader work.

Cliff classification includes the depth beneath the waterline. A bank two levels
above water with a one-level-deep bed presents a three-level wall.
`BoardRelief.DEFAULT_CLIFFS_INTO_WATER` controls whether detailed natural cliffs
meet the water directly or retain the normal beach/setback. When enabled, the
cliff-foot contour must feed both the surface mesh and the shore-distance field.

`BoardSurface.meetWetCliffs` intersects the actual submerged/dry wall triangles
at water height. It retains intermediate bends in that contact contour, rather
than connecting only the original rim samples. Flat pools are retriangulated;
graded surfaces refine affected rim intervals while retaining their interior rings.
`waterBoundary(edge)` publishes the derived contour to the field, so foam and
coverage follow the drawn shoreline. Near-duplicate vertices are merged to avoid
tiny reversed faces.

Submerged cliffs and projecting rocks also need the shared water optics.
`GpuTerrain.sculptVertex` and `terrain-sculpt.frag` encode the water palette
and fractional surface height while retaining the rock projection. Dry portions
must remain dry; a material correction cannot cover a geometric shoreline gap.

Adjacent water hexes at the same surface level can have different depths. They
share mouth profiles and slope beneath the surface toward their own depth anchors.
Picking and unit support use the canonical surface; `BoardGeometry.footprint`
also accounts for displaced shore corners. A visible waterline change therefore
needs corresponding footprint, support and field updates.

Natural riverbanks reuse `BoardRiver`'s existing width-noise sample at a shorter
world-space scale for small irregularities. The sample count, radius limits and
shore mesh resolution stay unchanged. The same contour still supplies the bed,
water, ice and picking geometry.

Open-water banks grade down across their existing rows instead of keeping a flat
shelf with a narrow drop at the water. Mouth stubs use the same grade on both
sides of each hex seam. This changes vertex heights without adding rows or shore
searches. Frozen-water banks use the same grade while their ice surface and
support contour remain fixed. Level molten banks keep a flat shelf down to a narrow
lip; beside a short descent lava uses the water's graded bank.

`terrain-sculpt.frag` uses its existing broad/fine material fields to vary the
soil/gravel margin above the waterline, with a narrower damp strip inside it. Above that strip `mesh.frag` keeps the
bank half as dark for another 0.9 to 2.4 m, farther up some stretches than others. Stones that stand in a channel also
carry a dark skin of silt and algae, which thins out towards their tops.
The material fade spans the full exposed bank with linear coverage, rather than
stacked height smoothsteps that compress it into a sharp strip. Both effects
fade below the dry rim to preserve the adjoining land's material. This
uses the existing bank and debris material roles, so snow, dune sand and
turf give way to exposed sediment before reaching the water. Depth-zero grass
and tropical shores retain turf farther down the exposed bank, with the same
sediment at the wet toe and below water. Their grass roots use the finished bank
and local water reference, including where that bank extends into a land hex.
Exposed bank vertices retain their pool's water-height reference; actual submersion still
controls water absorption. This adds no maps, passes or shoreline objects.
At the outer edge, the original material slots remain in use until their weights
fade to zero. On earth banks, cover then fades into soil before soil fades into
gravel, avoiding a visible third role being discarded halfway through the
transition. On positive-depth banks, grass and tropical turf finish fading into
soil at 60% of the bank; gravel starts at 90%. Depth-zero turf cubes the sediment
progress before these transitions, keeping the green cover closer to the wet toe.
Other covers retain their previous 90% soil transition.
Rock cliffs keep their existing strongest-two-role selection. Mixed-cover
draws also use the existing second role inside this narrow band to retain the fade.
The two-role limit within each material is unchanged, although the band activates
the existing second material lookup on more pixels. Exposed banks skip underwater
tint and caustics calculations, whose contribution is zero above the waterline.

Still, open clear water deposits fine sand along low natural shores. The
`beach-ground` material uses the grain and warm colour of `sand-ground`.
On a DESERT shore the sand picks up a warmer ochre tint in proportion to
the desert cover. The hardpan remains visible inland. The same rules for
currents and lake size keep river and pond banks free of beach sand.
The strip is a narrow rim along some shores and a broad beach along others, changing over a few hexes.
A steep bank up to a level high behind it is a dune face: the sand covers its foot, lies bare between the turf above
and thins out into the grass at the rim (`beachCover`, whose third part also replaces the bank's soil).
Mapped SAND beside such a shore lies smooth under the wash and gives way to
the wind ripples inland. Beside a river or a pond the ripples run to the bank.
No ridges follow the shoreline: parallel to a hex edge they read as raked. Where
a river meets a beach, both banks and the shallow bed use distance from the
same shoreline, with the tallest pebbles showing through the sand first.
Under the sea the sand runs on over the whole floor and thins out within 11 m of water whose bed is not sand, such as
a river's mouth (`TerrainShore.appendFloor`, `beachFloor`). It reaches a few decimetres up the dry bank, where the
beach takes over: carried to the bank's edge it would end there in a straight line. Elsewhere the shelf gives way to gravel 0.25 to 0.6 levels
below the waterline. Steep submerged faces stay rock.

At the foot of a raised dune, `BoardSurfaceBlend` samples the layer exposed
at the bank's elevation. The same layer supplies the shallow bed. In depth-zero
water the low parts of the margin collect some loose sand, using the bank's
existing variation. Grass patches exposed through the dune continue over
the rim. Level SAND still extends into the shallows.

`VulkanScene.beachEdges` supplies the water level of each shore edge.
`terrain-beach.glsl` uses the rendered height and slope to taper sand at the
foot of a rise, within the first quarter level. The meadow map uses the same
dry margin so grass can grow above the beach. The sculpt shader blends the
baked sand over the finished surface in the existing draw, sampling colour
with height and normal with occlusion only where sand contributes. The
board's terrain and movement rules stay unchanged.

On a one-level bank above water one level deep, `BoardRelief.band` rounds
the exposed slope into the level shore. Running a single curve from the
bed to the rim made the mesh steepest exactly where its normals faced up,
stretching the sand and leaving dark wedges in the sun. The exposed curve
uses the existing rows and keeps both ends fixed. The bed and the water
outline retain their own profiles.

Water-tagged ground stores its foot/rim distances in the wall-oriented order
expected by the shore material. Converting dry ground must swap these channels;
otherwise a slope's foot is shaded as a turf rim and produces a hard green strip.
Drowned cliffs already use the wall order and keep it. Depth-zero ownership is
encoded as `-1 - distance` in the second shore UV, then decoded before shading;
this reuses the existing vertex layout. Desert and Mars depth-zero surfaces mix
their original near-water sediment curve 50/50 with the broader deposit curve.
Their deeper beds retain the existing deposit textures and treatment.

Exposed depth-zero bars keep their existing relief above water. They follow one world-space field
(`BoardSurface.shallowBed`), sampled on `SHOAL_RINGS` contours a hex, and run on across a bank or the mouth between
two depth-zero hexes, which both shape it alike. Towards deeper water and over the centre, where a unit stands, they
sink to the game's depth. During bed material
preparation, the portions outside water coverage retain their own pool's height
and depth-zero marker too. This lets the same sediment fade cross the waterline
instead of cutting directly to dry grass or sand along clipped triangles, which
made joined banks look like a second coast. Already submerged pieces keep their
covering water's metadata. Geometry, water opacity and shader programs are unchanged.

Natural slopes facing water or dry land feather their shading normals into the shared ground at
the foot and crest, using the existing 1.5-metre contact distance capped at half
the exposed height. The submerged continuation can otherwise leave a steep
normal at the exposed foot, creating a sharp turf/soil seam. Both sides of a
wet/dry corner use the same feather so the grass/soil blend stays continuous.
Concrete and cliff faces keep their existing treatment. This changes only
the prepared vertex normals, not positions, triangle counts or picking geometry.

## Streams, falls and board edges

Connected water descends continuously over one- and two-level steps; larger drops
form falls. The stream surface, its bed and the adjoining banks share the same
mouth geometry. `BoardRiver` supplies the path and `BoardFlow` supplies currents,
so direction changes remain continuous across hex boundaries. Only water open on
five or more sides at its own level is a lake's still body, together with the water
beside it; a river that widens to two hexes or runs through shallows stays open on
fewer sides and keeps its current.
Current direction uses height first: direct descents take priority, and higher
inlets feed the branches of a level receiving reach. A branch can continue off
the board while another drains into a lower pool. Without height evidence, a
narrow channel entering at the board edge feeds a wider lake or ocean. For this
inference the whole opening must be less than five hexes wide. A broad coast can
have just one row of water left on the map, with few neighbours along that row.
Level water with no lake runs to its mouth (its hexes at the board edge, side by side) with
the lowest land within two hexes (ties go south, then east), so the rivers of the
standard map sheets, level from edge to edge, run. Level water that leaves the
board by two or more mouths and is nowhere five hexes wide (no hex has water two
hexes around it on every side) is a river throughout: its pools and braids are no
lake's body and run with it. Level water closed inside the board stays still.
An author's current on a water hex (`HexAppearance.current`, the side its water
leaves by; the editor's Current row on the hex's water card, stored as the
`water` appearance's variant `water/current-<side>`) takes the place of the
lowest-ground choice: the level water runs to the mouth reached first from the hex
that current leaves into, and is a river whatever its width. Height still comes
first: water with a higher inlet or a lower outlet follows its fall.
Closed lakes keep their local waves. Water and lava share the river routing,
the pressure calculation and the continuous current-field sampler.

On a level stretch with an inlet, an outlet and more than one possible path,
`BoardFlow` estimates steady flow when the board changes. Each open edge carries
flux proportional to the pressure difference between its ends. The solver
starts from the routing distances and balances inflow and outflow at each hex
for up to 48 passes. This carries a current across a wide section between
drops even when the width alone would suggest a lake. The current can divide
at a fork, slow as a channel widens and accelerate as it narrows. Simple
channels keep their routed velocities. Closed pools need no pressure solve.

Terrain chunks sample the resulting vectors into their existing fields.
At each water sample, every connected downhill opening pulls toward its
own edge with a weight that falls smoothly with distance to the opening.
The vectors can cancel at a divide. A single hex can feed falls on opposite
sides, with a slow middle and accelerating flow toward each lip. The upper
pool supplies the field out to the bowed crest. A single waterfall keeps its
approach speed, while multiple falls share the available motion.

A fast jet drags the slower water beside it along until both move together
(`WaterField.mixCurrent`). Neighbouring wet samples exchange momentum while
their speeds after bottom drag differ by more than .75 hex widths per second
over one hex width. Ripples and foam ride the current for up to .66 seconds, so
a sharper edge would tear or fold them. Two rapids that enter one pool therefore
merge and spread. Banks, rocks and free falls exchange nothing. The step runs on
the oncoming stream, before `GpuWaterObstacles` adds its narrow wakes.

The terrain builder measures the local downhill direction from the drawn
surface heights. It preserves lateral momentum and adds the missing downhill
component on the shoulders of a chute. Banks and free falls break the height
stencil. The bank distance gradient then turns the current along solid walls.
Both backends advect ripples and foam with the same filtered velocity, including
in thin water. All these corrections fit in the existing two current channels.
[Lava](gpu-magma.md) has a lower speed, more drag at the banks and a different surface treatment.
The approximation moves visible material over a fixed liquid surface. It
does not evolve liquid volume, flood neighbouring hexes or affect game rules.

Vulkan also carries surface history through that field. `VulkanLiquidTransport`
tracks two RGBA8 time slices per flowing liquid, with an 8 MiB limit per pair.
The compute pass traces each wet sample back through the midpoint velocity.
Water carries foam, suspended sediment and lateral turns from obstructions.
Sediment settles more slowly than the bubbles disperse. Lava carries cooling
age, compression and fractures, so a stretched raft exposes hot melt and a
slowing reach collects thicker crust. The two liquids use separate atlases.

The renderer interpolates ten steps per second on the gravity-adjusted liquid
clock. Holding that clock still freezes the transport. A rewind, a new board
revision or a jump of more than four steps seeds the surface from current local
conditions. The simulation runs in board space and preserves the depth and
picking buffers. `VulkanSprayCheck` compares identical views at two frame rates,
while paused and after a seek.

For drops of one or two levels, `BoardSurface` projects each sample along the
line between the two pool centres. The bed and surface follow the same eased
profile through the mouth. Its exact shared heights take precedence at bends and
forks. Each spoke stays between the centre and rim heights so that a neighbouring
chute cannot raise a ridge across a level spillway. On gentle grades the dry
bank meets the river halfway down and eases back to the plateau over twelve
metres. Lava channels share this bank. Built banks, sheer cliffs and falls retain
separate rim geometry.

For a two-level natural rapid, `BoardSurface.StreamSlope` places two lips in
each half of the descent, separated by short shelves. Each lip bends across
the current. Its position is constant along a given line of flow so the
profile stays downhill. The bed, water, rocks, standing foam and spray use
the same profile. Both halves still meet at the shared mouth.

On the high side, a wide feeder narrows between the resistant shoulders
before the first drop. The inset fades at the opposite end of the bank.
Two chutes sharing a bank each shape their own half. The river scours
the bed just inside the waterline, leaving the shared outline fixed.

A stream of depth 0 or 1 fills only the middle of its mouth with its channel. Shallows with 40 cm of water line its
banks (`BoardSurface.basin`). Toward a corner in open water the channel keeps its depth, or a bar would stand between two
arms of the same current. From the ends of the mouth the bed shelves off the banks to the same 40 cm in both hexes, over
the first metre and a half (`apron`). The water fades out over the gravel there and its edge crosses the hex's edge
without a step. Along the banks this shelf gives way over 9 m to each hex's own bed: bars and beaches in the stream, the
steep side of the pool below. Without it the beach ended in a straight line from the mouth to the stream's centre, and
the pool's bank began beside it as a dark cut.
The water's normals follow the same grade up to the end of a mouth beside a bank. At a corner that three pools share, all
three take the tilt of the plane through their levels, and a mouth between two pools of one level tilts where it drops
toward such a corner. Upright normals there left dark strips without foam along the hex lines. The normals stand upright
round the level middle of a pool (`BoardSurface.streamNormals`). There the tilt of a coarse mesh's last ring ran on to
the centre and drew the foam of a rapid out to a point with one straight side.
Beside a level mouth less of a descent is left. `BoardSurface.waterGrade` scales the grade to what is left. A difference
cut off at the pool's level began in a crease along a ray of the mesh, and the foam in a straight line on it. The foam of
a rapid also gathers over the first fifth of a level and thins out over the last (`fallen` in `water-river.glsl`), but
on a steep drop, which keeps its foam all the way.
The bank changes over that line too. A current running downhill bares a strip of soil and gravel along it, so on a grade
the turf of a depth-zero hex no longer grows down to the water (`quiet` in `mesh.frag`). `BoardSurface.bankWaterHeight`
keeps the true height over the water for half a metre beside the stream and lifts the ground out of its splash over the
next two. Lifted from the waterline on, the strip shrinks to nothing beside a mouth.

The rapid is cut into rock on both sides (`BoardRelief.rapidBank`). A high bank keeps its plateau up to
the edge of the gorge, but for a worn notch at the lip. Beside low land the hillside turns round the
corner and comes down next to the water as one slope: its contours run along the step below the upper
pool, bend round the corner and cross the channel. The beds stand out as broken ledges only near the
current (`rapidRock`), on both the pool's bank and the dry hex (`rapidTint`), and sink into loose ground
within about nine metres. Near the water the crest and foot of each cliff column line up across
the slope. The face can project out over a softer bed without crossing the
next column. Close up, extra interior rows resolve the ledges and short
diagonals keep the faces aligned with their shading normals. Corner rows,
the shore and the mouth keep their shared samples when adjacent chunks draw
at different detail levels. A few slabs broken off the beds lie half in the
water with their fragments between them, and the ground above stays clear, because loose stones on it
mean Rough terrain. The central two fifths of the hex width remain
available for the stream.

The cut uses the neighbouring cliff's projected bedding. The area of each
triangle on the three projection planes limits their weights, so a rounded
normal at the rim cannot stretch the cap across an upright wall. The
colour and normal maps resolve the same fine chips at close range.

The terrain shader needs a local water height even at dry vertices outside
the channel. On a descent the nearest segment of the waterline supplies that
height. The wet margin fades inland and the encoded water height on exposed
ground never exceeds the ground itself. Exposed strips of bed between the
stepped water samples keep the same damp margin as the bank. Where a steep
current scours the bed, less pale gravel shows through. The submerged bed
and rock projections still use the full column.

At a shared mouth both meshes use the tangent of the same downhill profile.
The three-way corners stay level. Travelling crests move down
the grade while smaller standing waves break over the bed. Both run on the
gravity-scaled water clock. Looking upstream from the lower pool, the bed can
sit above the camera. Projecting the eye ray onto the undisturbed water normal
keeps the bed submerged even there.

At water level the screen-space refraction search can fall short of the bed
and stretch an image of the submerged bank across the pool. Where the
sample is much shallower than the local column, the shader fades that image
into scattered light. Surface contacts and steep drops keep their detail. Looking
across a near bank, the sample jumps from its crest to the deep bed behind, so the seen path is capped at 2.2 times the
local depth and the water's edge stays soft.

Speed increases with the height lost. Whitewater builds below the lip and decays
into the receiving pool. A fixed noise sample on agitated pixels anchors the
breaking crests to the bed. The distance to the bank shapes the strands of foam
that trail through constrictions. Each phase forms its own foam before the
phases crossfade. Two finer samples from the same mipmapped texture, one per
phase on flowing or agitated pixels, break up the foam and scatter the highlights.
Even dense foam is torn into lace, because a whole patch reads as something floating on the river. In a rapid the bed
heaps the water into rolls with dark tongues between them. The threads of foam follow the nearest of six fixed
bearings, 30 degrees apart. Do not offset them by a fixed noise to hide repeating tiles: foam that travels through such
a warp stretches and folds. The spray's tile is over three metres wide instead, since a tile of a metre or two shows as
a grid from above. The common bend of ripples and foam (`water.frag`) moves them by .06 hex widths at most over 13 m for
the same reason (`water-river.glsl`). Foam gathers along some reaches of a bank and
leaves long quiet ones between them, except on a descent. More than about ten metres from the bank a rock's wake
keeps all its foam (`VulkanSprayCheck`).
The moving phases pick up fresh texture at zero weight as the cycle repeats.
On a descent the foam travels across the shelf and down the face. Both
phases use the undisturbed elevation as well as horizontal travel, including
when filtering their texture footprints. The flow blends fixed channel
bearings where it bends. In steep gaps narrower than a current sample,
the downhill slope restores surface motion lost to the neighbouring rock.
Raised crests break into whitecaps and the suspended air softens the light
from the bed. A crest lights up from inside only when seen towards the sun; from above it is a little paler
than its trough. Seen from above the water reflects little, so the sunny side of each wavelet is drawn brighter
than its far side (`wavelets`, `water.frag`). Up close (full strength under 17 cm a pixel, gone at 33 cm) the ripple band
is raised, more so in calm air, and sampled again a little down its own slope, which draws the crests narrow and the troughs
wide; without that the surface read as blurred paint. A finer copy crosses it, because the band's own waves are decimetres
long. That costs one more ocean sample per pixel up close. The long waves together and the ripples on them each have
their steepness limited (`waveSlopes`, `water-river.glsl`): a face steeper than a breaking wave turned away from the
eye and became a flat pale slab in a gale. Thin foam keeps some of clear water's blue, and a whitecap's edge is torn by the
same capillaries as the foam of a river.
A level reach marked as rapids can still churn without a net downstream
direction when there is no inferred outlet.

On a two-level descent with a natural high bank and at least one level of
source depth, `BoardRelief` seats staggered groups of local rock in the bed.
Only the buried part extends to the deep floor. The exposed crowns stay low
and clear of the unit anchors. Paved channels, flooded fields and frozen
surfaces keep their existing profiles.

`WaterField` uses the rock faces that intersect the water to split the
current. It leaves enough pressure in the approach to divert the two jets
around each block. A standing crest forms on the uphill face and the jets
leave streaks of foam as they rejoin. Spray starts on the wet side of that
same contour. Direct hits throw droplets up and to both sides, while glancing
hits skim along the rock. The slope of the local waterline controls how far
the wet sheen reaches up the rock.

Where the bed levels out, the incoming jet forms a hydraulic jump. Its width
follows the mouth and the upstream depth. The receiving pool owns one line
of turbulence and spray per inlet. It uses the same foam, waves and instanced
spray as a waterfall. Smaller bursts upstream launch relative to the local
grade, so the droplets follow the slope as they fall. On the 32x17 Kozice
Valley board, water descends from 0913 to 0812 between the sandstone banks
of 0912 and 0813. `BoardWaterSlopeTest` checks the four distinct drops,
spray origins, currents on both sides of the boulders and shared geometry.

`WaterField.Pools` estimates a waterfall's supply once per terrain build.
The current at the lip, the connected currents feeding it and their upstream
depths determine the effective width and speed. At a fork each outlet takes
a share based on its width and the incoming flow directed toward it. Equal
openings with no incoming current receive equal shares. The square root of
the share scales both the opening and the launch speed. The receiving pool's
depth has no effect on the supply. This is a visual approximation of steady
flow. It never drains a hex or changes movement rules.

At a shallow outlet, the riverbed rises above the water on the free sides
of the crest. The bed and the sheet share the same opening. Water gathers
into that opening before it leaves the ledge, and permanently dry strips
end at the crest. Exposed rocks below the lip take their water tint only
from pools below them.

The first strip of the waterfall mesh lies flat between the river and the
crest. It keeps the river's depth, agitation, foam and reflections. The bed
under a full-width approach stays submerged. The whole river passes the lip in
one deep, fast tongue, so the bed fades from view there. The tongue rolls over
the edge clear and green. Air turns it white, at once where the water is thin
and after a few metres where it is deep.

`GpuWaterfall` measures the vertical drop from the crest to each row of
the sheet. One level is six metres whatever the displayed level height.
Water leaves horizontally, so a faster current carries it farther out over
the lip without shortening the fall. At standard gravity the flight time
is `sqrt(2 * dropMetres / 9.81)`, about 2.21 seconds for four levels.
Foam and spray use the arrival time at the local height of the receiving pool.
Each column samples that height at its final horizontal position, including
the outward bend of the stream. This keeps the impact on sloping water.
Joined crests share a speed and texture phase at the corner. Deep tongues carry
farther than the thin veils beside them, so the curtain is not a flat wall.
OpenGL and Vulkan use the same `water-sheet.glsl` and `water-discharge.glsl`.
The coordinate along the crest and the time a packet left it determine which
strands are thick, thin or separated. `WaterDetail.curtainBytes` computes their
pattern once, as the second layer of the detail map. It lets drops fall from
clumps that hold together in front and shed filaments behind, which is how a real
fall comes apart. An exposure draws every drop out along its fall, as an eye or a
camera sees it: a frozen instant looks like chips of paint. `water-sheet.glsl` lays great bursts, ropes and fine drops over
each other. The ropes wear away on the way down and the finer drops, held back by
the air, take over. The texture's V axis is time, so gravity stretches every clump.
Foam is lit from all round and lets the sun through where it is thin. The folds
between the tongues lose the sun first and keep the cool light of the sky. The
curtain takes only part of the cliff's shadow, because light spreads inside it, and
`spraySun` averages that shadow over several metres of falling water, so that it has
no edge.
Where little water leaves the lip the curtain stays torn and wet rock shows between its streams. It ends in whole
streams: the last trickles beside it fade out, or they would hang before the rock as loose dashes. Only right above the
pool does spray close it and hide the waterline behind it.

A second, open layer flies up to a metre ahead of the curtain. Only the densest
strands survive in it (a pool agitation of -1 marks its vertices). It gives the
curtain depth and a ragged outline where a single sheet would show a smooth edge.
The strands blend softly, so they are drawn after all the curtains. The free sides
of a fall spread as they drop, a trickle less than a broad stream.

The river current, falling sheet, foam and spray share a clock that advances at
the square root of the scenario gravity in g. Changes in gravity preserve
animation phase. Wind and rain keep their own timing.

The bottom row supplies each spray launch with a position, crest coordinate,
travel time and thickness. The vertex shader samples the arriving water at
launch. An open gap stops new spray while the droplets already in flight
finish their arcs. Mist drifts with the recent wind. The splash and the mist
grow with the height of the fall, and mist hangs in the air longer below a tall
one. A puff takes its shadow from its middle, so a shadow fades through the spray
instead of cutting across it. The sun lights each puff as a round billow, and the
wider a puff has spread, the thinner it is. Seen from straight above, where the whole depth of the mist lies in the
view, it is half as dense, so the hexes of the pool stay readable. At a free side the spray flies in front
of the fall, because a single billow over the bank looks like smoke. The
upper limits per mouth are 80 puffs, 64 beads and 28 mist sprites. No readback or
per-frame mesh update is needed.
`VulkanWater.writeSprayRates` also wets the walls on both sides of a fall. Behind
and beside a tall curtain the rock is wet up to the lip.

The receiving pool uses two segments of that landing line for foam and
agitation. Its width and the height of its waves grow with the time the water fell. Waves need .6 of a
gravity-scaled second for each radius of the impact (`waterImpactTime`).
Falls that touch count their crest coordinate on from one to the next
(`WaterField.joined`), which keeps the pattern of the foam whole below a shared
corner. A pool takes its foam from every fall within two hexes. Foam persists
between surges, travels outward and drifts past the boil in rafts and flecks. The
spray also spreads the sunlight over the pool, so shadows are softer near a fall.
The sheet fades into the boil as it enters the pool, and from straight above, where the whole fall is on edge, over
much more of its height, so no hard ribbon lies on the foam. Both renderers draw the pools first,
then the falling sheets and finally the spray.

In Vulkan, the gradient of the landing distance steers ripples away from the
impact in world space. A surge reaches each part of the pool after its flight
and outward travel. The current pulls apart the resulting foam while bubbles
below it soften the reflection. These changes use the existing pool vertices.

Vulkan traces reflections into the same opaque colour and depth snapshot as refraction.
The copy covers the visible water bounds plus the allowed ray reach. Scene reflections
are disabled under a visibility mask and in tactical view, where the mask or the icons
would otherwise be applied too late. Larger wave facets steer the ray. Four refinements
of the first depth crossing locate a nearby bank, building, tree or unit. A growing
depth tolerance accommodates foliage while rejecting foreground silhouettes.
Rough water, screen edges and long or missing rays blend back into the existing sky
and clouds within the same Fresnel budget. Only the open surface and the level part
of a waterfall lip trace a ray. No scene geometry is drawn a second time.

At the bank the visible bed
can be farther away than the vertical depth suggests. The eye ray supplies
the extra optical depth there. On a steep grade a ray can pass through the
surface and miss the bed altogether. Scattered light fills that part of the
column so the sky cannot appear as a blue strip across the stream.
Near a flowing bank the mean deflection can consume the whole screen-space
search radius. Removing most of that steady offset leaves room for moving
ripples to distort the submerged join between the wall and the bed.

A gap in a falling sheet can reveal a lower pool belonging to another
terrain chunk. Vulkan blends the streams over the completed water surface
within the same pass. This preserves the lower pool without another scene
copy. Devices without independent color and ID blending use a screen-space
coverage pattern. The closest impact is projected onto the wave vertices. A
rapid's landing smaller than their closest spacing (`GpuWaterWaves.FINEST`) has
neither boil nor spray (`WaterField.impacts`): the boil would be a few flat
triangles, and spray alone hangs over calm water.
Spray uses the existing depth attachment to fade into the receiving water
and rock at the point of contact.

Water that runs into the board edge, rivers included, is cut off there with the
board and shows a cut surface. The cut shares
the surface's wave vertex program: its top vertices (colour G zero) follow the
waves at the same rest positions as the surface's border samples, so the section
shows the wave profile without a gap. Its bottom stays on the bed.

Beyond the board the water goes on. Before the faded features and the water blend,
`water-beyond.frag` draws the far side of every section (its back faces, a chunk's
`beyondRenderables`, same wave program) opaque black, depth-tested against the scene and
writing no depth. A view through the water that leaves the board therefore gets no light
back, as from water too deep to show its bed, instead of the sky that the surface alone
(at most `WATER_MAX_OPACITY`) would leave showing. Compared with the same views over water
that really continues past the edge, the affected pixels differ by a mean RGB error of 7–18,
against 74–118 with the sky showing (NVIDIA). Beyond a shallow edge the view is dark rather
than a continuing bed. The pass costs a draw per section material in each visible chunk,
with a constant fragment.

## Color, waves and interaction

`water.frag` shades open water, cuts and falling sheets. `water-motion.glsl`
displaces the surface, `water-river.glsl` carries foam and ripples with the
current and `water-sheet.glsl` shapes free falls. The spray pass uses
`water-spray.glsl` for flight and `water-spray.frag` for shading.

Vulkan draws the hexes that no current reaches (`WaterField.still`) first, with `water.frag` built without its river and waterfall
parts (`stillWater`).

`WaterField.palette` selects clear, Mars, volcanic or hazardous water. A board file's water tint (`BoardTint`) is a
dye: the purer its colour, the more it replaces the water's own green and blue (`waterDyed`), and a grey one only
lightens or darkens it. It also takes the place of the Mars and volcanic stains (`waterPalette`). Hazardous liquid
keeps its colour. Dyed water stains its shallows less than Mars and volcanic water, so its edge fades in over the bed.
`water-column.glsl` supplies the absorption and scattering shared with
submerged ground. Compatible neighbouring water at the same level blends
optical inputs. Ice and magma retain their own materials.

Depth-zero water has about 0.056 levels over its bed. The surface and submerged terrain share
`waterTransmission`, which builds the tint over the first 0.05 levels and caps transmission at 100% in each
colour channel. A coloured liquid keeps 2.7 times its stain there so a red river stays red across its fords.
Inland, the film absorbs less than the water below it, most of all blue, so depth 0 stays lighter and clearer than depth 1
from straight above too.
As the column deepens, clear water scatters back a share of each colour according to how much it absorbs.

`waterBody` brings the minimum opacity up to 30% over the first 0.06 levels in clear inland water and 0.10
elsewhere. The inland ramp fits the shallow shelf so the brightest band no longer outlines the deeper pool.
Less light returns through this thin layer over gravel than over bright coastal sand. The two grades blend
with the same `waterCoast` field as the rest of the column.

Washing away fine soil lightens sand and gravel by the same 35% (`washedBed`). In `mesh.frag` the gravel
sampling footprint grows over the first few decimetres of water, varying with the sediment so larger stones
remain distinct. Deeper down the length of the light path sets the footprint. In shallow water, ripples
modulate the light returning from the visible bed as well as the water above it. Focused sunlight builds
more gradually below the surface than reflected light does above it (`shore-wetting.glsl`).
The first 0.012 levels keep the soil's own tone, or the still colourless edge of the water would draw a pale line.
Over the last 0.035 levels before the waterline the surface thins to a film (`water.frag`), and the bed keeps the
sun's glint that the surface gives up there (`boardSurface`), so the two meet without a step. Foam and the water
against a wall keep their full strength.
A crest glows from inside when seen towards the sun and hardly at all from above. A level orthographic lake can mirror
the sun across the whole screen, so there only a trace of that sheen stays on the waves; the sky they reflect draws
their relief. A clear sky is pale and bright low down and deep blue overhead (`water.frag`), and a steep face mirrors
the next wave and through it the sky, never the land. Up close finer ripples cross the shortest simulated waves.
With water effects off no wave moves, but the still ripples of the detail map keep pools from lying dead flat.

Clear water comes in four kinds that grade into one another, at 6 m a level
(`waterKind` in `water-column.glsl`; whoever shades water sets the file-scope `waterStill`, `waterCoast` and
`waterOpen` first). The colours are what a midday view from straight above shows at depths 1 to 4 (sRGB):

| Kind | Where | Bed light kept at 1 / 2 levels (green) | Depth 1 | 2 | 3 | 4 |
|---|---|---|---|---|---|---|
| River (`waterStill` 0) | running water | 36 % / 13 % | 69 95 79 | 60 82 70 | 57 75 67 | 57 71 66 |
| Lake (`waterStill` 1) | ponds and small lakes | 43 % / 18 % | 47 92 83 | 39 80 72 | 35 69 64 | 34 63 59 |
| Coast (`waterCoast` 1) | a sea or a large lake along its coast | 52 % / 27 % | 37 122 123 | 28 101 107 | 27 82 93 | 27 73 89 |
| Open sea (`waterOpen` 1) | the same water far from land | 58 % / 34 % | 31 122 135 | 23 95 120 | 24 81 116 | 25 68 112 |

The sea follows clear natural water: over pale sand it is turquoise at 6 m and turns to a deep blue by 24 m, because
the bed's light still counts there. A real lowland river or a green pond is opaque below 1 to 3 m, so all its depths
look alike. For play they do not here: `waterScatter` adds the bed's light scattered once more on its way up, which
fades with depth (`exp(-.83 * levels)`) in every kind. Steps of depth differ by 9 or more (CIE Lab distance) at sea and
by 3 to 11 inland; a river's depths 3 and 4 are the hardest to tell apart, since the sky it mirrors sets a floor.
The large-scale variation of tone stays small (`waterBody`), or it would read as a change of depth.

`TerrainShore` decides the kind once per hex. The sea (`sea`) is open water that holds still: a body with a hex three or
more steps from its shore, and the corners of it that the map cuts off (`cutCorners`). Such a corner lies at the level
of open water that makes up most of the water there, leaves the board by one mouth and reaches no further inland than
that mouth is wide; `BoardFlow` gives it no current. A river is longer or crosses the board. The same set of hexes gets
the beaches and the sandy floor, so the colour of the water and of its bed change together. Deciding by the current at
each pixel instead would draw a rim of other water along the slow edges of every river. `GpuWaterExposure` averages the
kind within about a hex into the alpha of its lower half (0 a river, one half a still lake, 1 the sea;
`waterClearness`, `water-wave.glsl`), so a river's mouth blends into the sea, and land counts for none.
`waterOpen` rises smoothly from 0 within 60 m of land through 0.5 at 120 m to 1 at 180 m (`waterOffshore`). In nature
the sea does turn from green or turquoise to blue offshore, as silt, dissolved matter and plankton thin out, but over
kilometres; here it happens early so that open water reads on the map. That distance is the red of the same lower half,
two chamfer sweeps over its lattice when water coverage changes; it follows the coastline, where the four directional
fetches would draw a box. The absorption and the tones are set by eye against published attenuation of clear oceanic
and coastal water. The bed under a coast loses exactly what its column absorbs (`waterVeil`). The cut at the board edge
shows the deep tone of the same kinds, and turning off water effects leaves them intact.

Rocks and wrecked structures on the bed dim with it. Units do not, or players would lose them from depth 3 on: a unit
keeps its own colours in at least half of its light in a river or a lake and a quarter in the sea, at any depth
(`waterVeil`), with the water's scattered light over it. `unit.frag` marks its pixels in the opaque snapshot by writing
an alpha one code below opaque, which shows nowhere else, and `incident` returns that mark to the water, its cut at the
board edge and the ice (`waterBedTint`).

`GpuOcean` runs three 128×128 cascades over 250, 55 and 12.5 metre patches, side
by side in one texture, so each transform stage is one draw for all of them: 16
draws a frame. Each cascade owns one band of a fetch-limited JONSWAP spectrum
with Donelan-Banner spreading, cross-faded in power with its neighbours, plus a
low, narrow swell so calm open water keeps moving. Amplitudes are in metres: the
spectrum of a full gale (wind 1, about 20 m/s) gives roughly 3 m significant
height with 70 m crests, a moderate wind about 1.7 m, calm about 0.3 m of swell.
The sea never answers to less than `GpuOcean.CALM_BREEZE` (0.1): the game's Calm
is any wind too light to matter to play, not dead air, so calm water carries a
light breeze's ripples and wavelets where it is deep and open. The spectrum itself
has zero short-wave power at zero wind and grows smoothly through light air
(wind 0–0.15); the numerical minimum wind speed used to keep the spectral
peak finite generates no chop. The residual swell remains
at a roughly 110 m wavelength, about an eight-second period at standard gravity.
As art direction, a full gale is drawn so its tallest waves, crest to trough, reach
`GpuOcean.MAX_WAVE_HEIGHT`, so its crests fold and foam visibly from a tactical
camera. The gain grows with the square of the wind (`GpuOcean.storm`, `u_storm` in
`ocean-initial.frag`); calm water stays physical. Running water divides its
ripple band by the current gain (`GpuOcean.gain`, `u_waterStorm`), so a river's
short chop keeps its real height whatever the configured maximum. Scenario gravity sets both the spectrum's
amplitudes and its wave speeds. In vacuum (`GpuTerrain.setVacuum`, from the visual
pressure, which zero gravity forces to VACUUM) or at zero gravity, `GpuTerrain.update`
derives an airless presentation from the source tiles (`BoardScene.Tile.lunar`): every
surface except CONCRETE uses LUNAR, and the vegetation, snow and black ice disappear with their labels
(trees, grass, plant and fungus scatter, fields, felled timber, biomes, swamp). The
tiles are `barren`, so the relief's field cover grows no shrubs on them; lunar-theme
ground with air keeps its shrubs. In vacuum with gravity, water and hazardous
liquids freeze through the existing ICE flag (`Tile.frozen`) and keep their depth and
labels, magma stays molten, and loose stones, field stones and rough boulders stay.
At zero gravity nothing lies loose either: scatter and field cover go (the tiles are
`bare`, which `BoardScatter.allowed` also denies the relief's field stones and shrubs),
rough boulders give way to bedrock outcrops
([Rough terrain variants](gpu-rough.md#zero-gravity)), and all liquids, magma crust and ice are removed. Each
hex's positive water depth is subtracted from its elevation, and its depth/level
labels become the resulting ground level. Bridges gain that same depth in relative
height, including their height labels, so their decks stay at the original absolute
level. Rendering, picking and support use
this same snapshot after the existing terrain rebuild publishes it. Returning
to air and positive gravity restores the source terrain; game hexes remain unchanged.
Waves travel downwind at their deep-water speed. The choppy displacement gathers
the surface towards each crest, the more so the stronger the wind, so crests are
sharp and troughs broad; that compression, and therefore foam, sits on crests, and
a gale reaches the configured height.

A change of wind never replaces the sea. `ocean-initial.frag` generates the new
spectrum on the GPU in one draw, from normal deviates fixed for the session, and
the spectrum pass blends from the old spectrum towards it over
`GpuOcean.TRANSITION_SECONDS` (8 s). Every wave keeps its phase and keeps
travelling: waves along the new wind grow, the others die away, and foam already
on the water drifts on and thins. A further change during a transition first
freezes the blend where it is, in one more draw, so the sea continues from how it
looks. Nothing is computed on the CPU per change, so dragging the wind sliders
costs two small draws a frame and no hitch. `GpuOcean.wind()` is the eased wind
the sea currently answers to; water shaders read it as `u_waterWind`, and
`u_waterDrift` integrates its travel, so ripples, gust patches, fetch weighting
and foam turn with the waves instead of snapping. Other wind-driven effects keep
the raw `u_wind`.

One finish pass writes, per cascade, slope, height and persistent foam, and for
the longest cascade the displacement and crest compression that move the mesh.
Foam seeds where the steepest crests fold, drifts downwind and thins over a few
seconds. It spreads mostly along the wind, so the simulation itself draws it out
into streaks, which follow the wind as it turns. How much of the sea shows whitecaps is
set directly, not left to how steep the configured sea is: `GpuOcean.foamCover`
gives the share of open sea showing whitecaps up close for a wind, none up to
`FOAM_ONSET`, then rising along `FOAM_CURVE` to `FOAM_COVERAGE` in a full gale.
The defaults keep the gale's foam as the fixed seeding they replaced drew it at
12 m and 1 g (26 %), and give some at half wind (about 3 %) where that had
almost none. The finish pass records how white each texel of open sea would
show, the surface's lace averaged over its noise, in the ripple result's alpha;
each frame a one-pixel pass (`ocean-foam.frag`) compares its mean, the smallest
mipmap level, with the target and moves the crest compression at which the
swell's and the chop's foam seed, both together. The share follows a change of
wind within about twenty seconds and holds whatever `MAX_WAVE_HEIGHT`, gravity
or choppiness. The shader draws
foam dense where it is fresh and frays it into lace; from afar the lace fades
rather than hardening into patches. Detail maps stay fixed in the world: turning them with the wind would
sweep them across the whole board whenever it changed.

`waterWaveEnergy` (`water-wave.glsl`) gives each cascade's share at a point: the
water's own part (bank, depth, current) times the fetch's part (open water across
and upwind). The open surface takes the fetch's part, the broad noise and the gusts,
which vary only over tens of metres, from its vertices (`water-waves.vert`); a fall's
sheet reads them per pixel. Long waves need depth, room across
the water and open water upwind (`GpuWaterExposure`); bays, narrows and shallows
keep only chop and ripples, and every cascade dies out at a real bank. Water that
reaches the board edge continues past it: the exposure map repeats the edge hexes
beyond the board, so a lake or sea that touches the edge has unlimited fetch across
it while a river leaving the board stays narrow. The shore field already treats an
off-board edge as a mouth, not a bank. Descents, falls and ice have no fetch, so
they keep their own current-driven surface. Shading follows the same swell attenuation
as geometry, with only small floors for shorter wind waves; shallow or sheltered
water cannot regain an open sea's swell through a shading floor. In calm air the
long band's exposure uses the available open water rather than an arbitrary local
wind bearing. Waves fade
before elevation transitions, retaining the existing rounded stream descent. This
is a rendering approximation, not a hydraulic solver or a change to movement rules.

Near land the renderer uses `coast-field.glsl` to estimate the
shore normal from the signed bank distance. An offshore probe limits surf in narrow inlets.
The wind raises stronger breakers on exposed shores. Their spacing contracts
towards land, so the crests slow as they approach. Wave sets arrive at different
times along a beach. Two scales of the existing water noise travel with
each breaking crest, leaving patches of foam that thin behind it.

The water fragment shader uses the incoming swell and wind chop before shallow-water
damping, so the lee of an island and small calm ponds stay sheltered. The gravity-adjusted
liquid clock drives the wave sets. The water and terrain shaders sample the same `shoreWave`
as a sheet runs up a sandy bank. Bank height limits the run-up. Water drains between
pebbles and grass blades on exposed bars, so `mesh.frag` reduces the reflective film and
foam by the share of gravel and turf still visible through the sand.
The water level used for picking, movement and support stays fixed.

A current raises riffles a few metres long that travel with it and catch the light
(`riverDetail` and `riverSlope` in `water-river.glsl`). One
field read 0.3 hex widths upstream tells where the current comes out of open water
onto a bank, a bar or a rock (the bank is nearer here than it was upstream) and
where land lies just upstream (the lee of a point or a rock). Within 0.2 hex widths
of such a bank the foam noise gathers into a lace drawn from the detail map's
network, its strands thicker towards a patch's core, and the water under it
lightens towards its shallows' colour (the body's shallow-to-deep blend eases back
by up to 35 %). Beside every bank the shear draws a little foam into thin broken
lines that follow the bank. The open channel carries no bank foam. A bridge pier standing
in running water is a bank in the field (`WaterField.Pool`, the shaft's outline
from `BoardBridgeFooting.pierShaft`), so the current foams round it as round a
rock. In still water piers stay out of the field, whose waves die at every bank.

At a retaining wall the water keeps significant depth right to the edge.
`riverWall` compares depth with distance to the bank, so a sloping beach
keeps its shallow wash. The current carries crests past a steep bank, briefly
exposing up to 38 cm of wet wall between them. Vulkan uses the depth of the
visible wall behind the water. OpenGL estimates the exposed strip from the
view angle and the change in shore distance across the screen. Crest height,
current speed and local agitation drive patches of breaking foam. Both paths
reuse the river detail samples and keep the mesh, depth and picking fixed.

Each of the two advection phases draws its own foam and fades it whole, so the
cover holds steady through the cycle. From afar the detail map's mip levels average the lace away:
at 60 px a hex it is a light speckle, at 30 px a hex the river is its plain colour. A
running pixel pays the rapids' two detail reads, and within 0.22 hex widths of a
bank the upstream field read and the foam's arithmetic; still water does not:
`waterFlowShare` (`water-current.glsl`) starts at 0.001 hex widths a second, because
a still current comes back from the field a hair off zero and a share above zero
would send every lake pixel down the running-water branches. Large
clear/silty patches are not used to indicate flow, and the coarse churn and
broken foam patches belong to rapids, descending water and falls.

`WaterField.surfaceCurrents` derives the renderer's current map from `BoardFlow`
once per terrain update. It extends small motion into connected still water with
a smooth four-hex fade, before the existing field kernel interpolates between
centres. The tail cannot cross land, ice, lava or a surface-height change, and
cannot carry a fall's fast approach into a lake as rapids. Changes to this derived
map use the existing field/chunk invalidation, including removal of an inlet.
It does not change routed flow or gameplay state, and distant lake interiors stay still.

The current-speed blend (0.001–0.10 hex widths/s) controls river detail, wind-wave suppression and shore wash.
Bottom drag slows surface advection across shallow columns (0.02–0.45 levels). Over a shoal, `water.frag`
uses the difference between the routed and slowed current shares to retain short ripples. This also keeps
draining surf from doubling up on river foam. Drifting foam thins over the shelf while fresh foam still
forms at standing crests. These effects follow continuous depth and leave transport speed unchanged.
A full current's banks take no
lake surf, surge or wind-drifted foam band. Descents and falls keep their own
agitation. Running water is too narrow for the wind to raise a sea on it. Above a light breeze
(`waterWindShare`) a level reach takes only the ripple band, the short steep chop
of a short fetch, read where its current has carried it (the same two restarting
phases as its detail maps), so the chop travels with the flow plus the wind; in a
gale its highest crests break into small flecks. In calm air a river shows only its
current's own ripples, so an opposing wind never makes it appear to run backwards.
A descent keeps its own current-driven surface: its mesh normal, exactly up on
level water, tilts from the lip, and the tilt both removes the wind's chop and
broadens the sun's glint, since water running down a slope is broken. A mirror-like
glint there would trace a thin static line along the descent's curve. Bed caustics
follow neither wind nor current.

Only the longest cascade displaces geometry; shorter ones exist in the normals.
Shading separates a broad normal (swell and some chop), which lights the waves so
they read from a tactical height, from the full normal used for reflection and
glitter. Crests glow turquoise with light scattered through them, strongest when
looking towards the sun. Air/water Fresnel uses a 0.02037 normal-incidence
reflectance and a fifth-power angular response.

The shared local lights (`lava-lighting.glsl`: lava, burning hexes, luminous fungi,
fireballs and weapon fire) reach water as the sun does. Their irradiance on a level
surface lights the water body, foam, falls and spray. Pools and the glassy part of
falling sheets also mirror them, with the water's f0 and the same antialiased roughness
as the sun's glint, each source through its own size-widened lobe; a beam or flamer
stream mirrors along its whole length. A pool or fall pixel walks the light list once
(`waterLocalLighting`, which calls `lavaLighting`): the walk gives the level irradiance
and the highlight on the wave facets, and on a fall also the highlight on its sheet.
`waterLighting(false)` therefore leaves the local lights out of the sky and sun
irradiance. Spray and board-edge sections take only the irradiance, through
`waterLighting()`; spray gets no forward-scattering glow from them. The submerged bed
receives them through `shadeSurface`.

Orthographic views use a soft ceiling on direct sun glare: their parallel camera
rays can put every level water surface at the mirror angle simultaneously.
A glint (`water.frag`) grows with its square while it is weak and levels off at 1.5 % of the sunlight on white level
ground, so only a trace of sheen stays on the waves. Its lobe is as wide as that of a surface of roughness .42 or more:
a sharper one lights single facets, and a stronger limit strews a lake with flakes that read as scraps floating on it.
At up to 33 cm a pixel a finer copy of the shortest waves breaks the glare up.
Highlight colour is preserved. This is a readability
choice at normal exposure, not a physical reflectance limit. It applies to pools
and waterfall sheets with effects on or off; perspective reflections, sky/cloud
reflections, local-light reflections, foam and the shared scene exposure remain
unchanged.

The FFT targets belong to the renderer, rather than individual hexes. Rapids keep
their existing current-driven patches. The **Water effects** control under Tuning →
Terrain (on by default) disables water effects: the simulation stops, waves no
longer displace the surface, and currents, foam, ripples, glints, wakes and bed
caustics no longer draw. If setup fails, water keeps its static ripple fallback. Game
elevation, picking and unit support remain canonical.

Water first establishes its nearest boundary, displaced surface or board-edge
section, in a depth-only pass into a target of its own (`GpuWaterDepth`), then
blends its colour over the already-rendered bed and units, discarding any fragment
behind that nearest boundary (`waterHidden` in `water-uniforms.glsl`). A section
therefore shows only where it is the first water a ray meets: the far side of a
zig-zag board edge faces the camera too, but is seen through the surface or the
near section. Both passes use the same displacement program (`invariant gl_Position`)
and cached mesh ranges, preventing rear waves from blending through foreground
crests at grazing angles. Fog stops at the nearer of the scene depth and that
boundary. The scene depth itself keeps the bed and units, so unit outlines,
tactical overlays and weather never see the moving waves. This OpenGL pass reflects
sky and cloud lighting only.

Unit contacts follow the animated model, not just the unit's hex center.
`GpuWaders` supplies waterline interaction for posed units. `VulkanSplashes`
observes falls and attached-suit releases to emit bounded spray and foam. Frozen
and molten terrain are excluded from ordinary water-entry effects.

## Detail and resource ownership

`BoardSurface.renderBed` can omit intermediate radial rings at lower terrain
detail when the new planes stay within the height-error bound. Shorelines,
shared mouths, material boundaries and the center anchor remain fixed.
Shallow exposed bars, descending streams, ice and molten terrain retain their
complete bed. Normals are computed from the canonical bed before material splits,
so changing render detail does not create lighting seams.

Each cached `VulkanWater.Section` keeps the field samples, pool meshes and
falling sheets for its terrain chunk. Each patch owns its spray seeds so
reusing a section also restores the spray at the foot of each slope.
`VulkanWater.pack` joins the fields into an atlas and resolves patch
coordinates against that layout. Pools draw before the falling sheets.
Water and lava have separate fields.

Level pools are resampled on a world-aligned triangular lattice, 3/6/12 metres
at full/medium/coarse LOD, retaining every boundary sample so neighbours share
their edges. Concave bays keep only triangles inside their outline and fall back
to the canonical faces if the triangulation does not follow it. Slopes keep
every outline point at its own height. They sample the canonical profile
on a 1.05 m lattice at full detail, keep the original rings at medium detail
and use a 6 m lattice at coarser levels. Distant convex pools remove redundant
collinear boundary samples after displacement has faded. An open hex then needs
four triangles. The fade honours configured
LOD thresholds and hysteresis. Shared indexed vertices reduce vertex traffic,
and water shading uses each pixel's projected scale.
