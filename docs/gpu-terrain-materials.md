# Terrain geometry and materials

[Docs index](README.md) Ãƒâ€šÃ‚Â· [Class responsibilities](gpu-code-map.md)

The native board separates game terrain, finished geometry and shading. The game
provides levels/types/exits; CPU builders derive a shared surface; shaders add
material detail. Geometry changes affect picking and support, while texture relief
changes only appearance.

## What does what

| Code | Responsibility |
| --- | --- |
| `BoardGeometry` | Board/world conversion, common surface queries, bounds and picking integration. |
| `BoardSurface` | Finished topography: plateau, road approaches, water bank/bed and surface-role data. |
| `BoardRelief` | Canonical corners, stepped profiles, cliff rows, transition bands, shore shapes and rock placement. |
| `BoardConcrete` | Constructed slab outlines, retaining walls and joins. |
| `BoardRocks / BoardShape` | Reusable rock CPU meshes; placement stays with the feature/relief builders. |
| `BoardRough` | Authored rough variants whose drawing, picking and support use the same placement. |
| `GpuTerrain` | Worker preparation, installed chunks, resource ownership and rendering. |
| `TerrainLod` | Projected-size render sampling; board dimensions do not select quality. |
| `GpuAssets / terrain-sculpt.frag` | Material resources and the main geological surface program. |

## Canonical geometry

Anything adjacent meshes share must be derived from the same board data and world
position. Corners use an integer lattice; all three adjoining hexes compute the same
corner. The higher hex owns a cliff and its foot coincides with the lower boundary.
Rows at fixed absolute heights let cliffs of different spans meet without cracks.

`BoardRelief` combines an inset face, broad buttresses, bedding/joints, a caprock rim
and a talus foot. Its corner fillets and transition bands must preserve a usable top
and shared edge samples. Decorative displacement remains bounded; picking bounds must
include the permitted horizontal overhang and vertical headroom.

Tall natural transitions use elongated joints along a shared oblique strike.
The same joints connect vertical ribs, breaks in the caprock and deposits at the
foot. Smaller slopes keep their soil mantle and quieter jointing. Fallen-block
groups sample recesses in the actual shaped face; they reuse
the existing assets and clearance checks. A high wall with a dry foot leaves the most and the largest. The sampling grid stays
fixed across dressing LODs. No additional terrain subdivisions are introduced.
The transition band and rock relief share the talus-height field; fallen blocks
use it too, so the deposit does not repeat a uniform horizontal band.
The heap of blocks takes about a sixth of the wall and never more than some three metres, so a cliff is mostly rock. On
the Moon it is a drift of dust instead, up to about a third of the wall (`BoardRelief.talusHeight`).
Where a rock wall ends between two natural banks (three levels at one corner, no road or concrete), the banks
give way over .55 of a level instead of .35 (`BoardRelief.wallEnd`), or its end shows a dark crease.

Grass/dirt and snow use soil/cover mantles on small steps, exposing rock on taller
faces. Desert, Mars and rock retain steeper geological profiles. Unmarked one- and
two-level steps in open concrete form planar slopes with sharp edges. Authored cliff
exits and taller drops form vertical walls. A step between concrete slabs also forms
a wall when either slab supports a structure. `ConcreteFit` fits the full length
of a quay or retaining wall clear of the foundations and their walkways. This keeps
adjacent hexes of a connected building from adding overlapping panels along the
same stretch of water, as at 2520–2620 on `A Dam'd Shame`. The shoreline holds the
shared corner in place while the inland corners follow the retaining wall, giving
the industrial pavement at 4723–4728 one straight wall from shore to shore.

`BoardConcrete` owns the fitted corners shared by the top, neighbouring ground and
shoreline. Transition bands use those fitted edge normals, keeping a straight rim
and a constant slope width. Dry retaining walls meet along a straight joint between
their fitted landings. At a three-level junction the middle landing divides this
joint into two spans. A flat pour uses its face normal. Where the fitted corners
cannot share a plane, the surface follows the relief grid and shares normals
between triangles within each pour. Adjacent pours keep their own normals at
a turn. At the board edge the slope stays in the upper hex and its foot sits on
the lattice corner. The outer cut keeps its own face normals and the board outline.

The yard and straight, axis-aligned walls use one 4.8 m joint grid with a common
origin. On diagonal walls the grid ends at the coping. A fixed frame along the
rim projects the cast map, normal and cavity detail down the wall in world
height. Courses follow game levels. The wall profile carries the position along
each pour so an inside corner gets a single seal. The coping, footing and joint
chamfers perturb the lighting normal when normal maps are enabled. All of these
details use the same maps and draw pass as the surrounding concrete.

A dry slope of one or two levels is loose ground that rain has worked on. `BoardRelief.transition` mixes an evenly
rolled bank with a hollow one, steep under its rim and running out at its foot (`scarp`). A gully is where the slope is
hollowest, so it starts under the turf and ends in a fan of earth; cut into the finished face, its upper end overhung.
`gullies` adds the spurs and slips between them. Both vary in world space, bend on their way down and leave the rim, the
foot and the game's elevations alone. Slopes beside water or paving and explicitly marked cliffs keep their own profiles
(`worn`, `Corner.open`), and snow lies in smooth drifts.

On grass, `erodeSlope` (`terrain-cliff.glsl`) finds how far rain has taken the turf (`strippedTurf`): first where the face
is steep and in the rills, more on two levels than on one, and least along the rim and the foot. Turf does not end on an
edge. It thins out over a metre or two into tufts and single dry blades (`openedSod`), the soil between them dark with
roots (`openedEarth`). An outlined patch with a shaded edge looked like carpet lying on the slope. The patches come from
gradient noise in three dimensions: read from above they would stretch down a slope, and interpolated values show the
squares of their lattice. The heights of the scans have no say in it, as they jump where two patches of a scan meet. Up
close the turf of a slope has the same fine blades as level ground, laid on from three sides (`grassSurface`). The soil is
`temperate-bank`.

`erodeSlope` works out its tuft noise only where turf breaks up. Without those conditions the ground pass was slower even
where no grass grows: on Mountain Lake (Savannah) at 4K it took 6.2 instead of 5.0 ms from afar and 5.4 instead of 4.5 ms
up close (RTX 4070 Laptop, High), for the same picture. Whether turf or earth shows is settled once per pixel, before any
texture is read (`prepareCliffPair`).

Dry ground carried up beside a road's ramp follows the step it runs into: its turf opens as that step's does (`wornSoil`,
`openedTurf`), and it bares rock (`cutBank`) only beside a step that is itself a cliff, so the two meet without a seam.
Behind a beach a bank's bared soil is sand (`beachCover`, see [water](gpu-water.md)). From 100 projected pixels per hex the
grass engine's blades stand on the gentler parts of a slope; see [grass rendering](gpu-grass-rendering.md).
A meadow dries towards any convex rim only in patches (`groundToneFor`), never as a
yellow band tracing every edge. At the river, the exposed soil continues through
the waterline and fades under the submerged gravel. The same depth threshold
(`GRAVEL_LINE`) controls both parts of the transition.

Poured tops use six triangles and a rectangular cast wall panel uses two. A road cut,
water contact or junction can require additional boundary vertices. Concrete keeps
its own material down to the foot, without a rock foundation or fallen rubble.
Along a level paved edge, the adjacent soil blend refines its interior while preserving
both slab endpoints. Adding a midpoint to only the soil side can expose a hairline
crack when the GPU rounds the projected positions.
In the shader the neighbouring ground creeps over that straight edge: `VulkanScene.pavedEdges` lists each level edge
between paving and soil with the neighbour's material and family, and `kerbCreep` (`terrain-footprints.glsl`) spreads its
crumbs or turf over the slab in lobes, some three metres at most, with a ragged seam between them, toned and worn as
the ground they come from (`familyPigment`; turf goes through `grassSurface`, as the meadow beside it does). Cracked desert and mineral ground carries its plates on to that ragged edge (`bankDeposits`). Thin dust
drifts up to 9 metres further in. A side that a road or railway crosses stays clear.
Weathering (`yardAge`, `terrain-concrete.glsl`) tones each pour of three by three slabs apart, repairs a few slabs paler
or darker, and adds stains, old spills and a crack across about one slab in six; weeds root in the joints where the
board has turf.
A natural step of up to two levels above paving, a paved road included, slopes back inside its own hex
(`BoardRelief.room`, `band`), so its foot ends on the paving's straight edge; a roadless cliff stands on that edge.
A bank's corner that stays on the lattice beside paving (a paved road changing level, a road ramp, lower natural
ground beside the paving) never stands out over it (`computeCornerOffset`).
Concrete shores continue vertically to the water bed using the same fitted boundary
as the land; no independent shoreline shortcut or sloping beach crosses that wall.
Fitting defaults to Everywhere. A material boundary on one ground plane can move
beside buildings without changing their support height. Structures on the concrete,
water contacts, height changes and road ramps keep the foundation constraints they
need; merely being near a building does not pin the surrounding paving.
The water hex owns the submerged panel. The land column stops at its rim so those
faces cannot overlap and flicker. Where sloping water rises above that rim,
`GpuWaterCover` uses the actual water height to split a wall on the shoreline.
The covered portion keeps the same concrete finish as the panel below it. Paved
channels carry their full width down a grade so the bed stays deep across the
shared edge, including the spillway between 2721 and 2620 on `A Dam'd Shame`.
Both GPU views omit the legacy `quay_fluff` sprites (`fluff:100`, used by
`Templates/SeaPort.board`). Projecting those painted walls onto the seabed leaves pale
wedges outside the actual quay. Tactical columns and water use the same fitted corners.

Natural tops stay exactly at their board level. An ordinary flat hex, including map
edges, uses six triangles at every detail level. Cliffs use twelve
columns, slopes six, with six absolute-height rows per level. Concave road cuts retain twelve slope boundary
samples and twenty-four cliff samples on both sides of the join. Their planar tops keep
those boundary vertices. Rounded cliff tops also refine interior shading samples,
including tops whose shape permits a centre fan. Their boundary normals and
rim/foot distances must fade locally instead of interpolating across a whole
plateau. Both fan and concave triangulations use the same adaptive edge sampling;
only near-degenerate slivers at the floating-point precision limit are protected
from subdivision. No outline vertex or playing height moves.
Mixed-material tops subdivide only where sampled blend weights differ from linear
interpolation by more than 4%, down to the existing detail-dependent spacing limit.
Ordinary homogeneous tops without rounded cliff rims remain six triangles in
the submitted mesh.
Natural material contacts share a world-space cover field with grass placement.
Their nominal half-width is seven metres, with bounded irregular edges. The shader
combines that broad gradient with texture-height contacts, softening transitions
between themes while keeping pure tile centres and visible material detail.
Material detail belongs in the fragment shader: world-space wear exposes soil and
rock on low-poly slopes without relying on small changes in mesh normals.
The desert hardpan sources have their row/column tone bias removed, so the six-metre
repeat does not line up into bands. Other sources keep intentional bedding, ripples
and directional features.
Additional ambient wear follows those materials' existing height, cavity and normal
maps, with continuous ground fields controlling its strength. Each ground family
has its own recess/crest colour response and balance between grain-height wear
and chipped mineral edges. It does not place independent slash shapes on the map.
This is ordinary terrain material construction in `terrain-materials.glsl`:
cover erosion participates in layer blending, then pigment wear applies before
lighting. Both always run at full strength.
It includes the broad pale exposed-rock patches on desert hardpan, the related
mineral exposure in other families, rim abrasion and worn organic cover. The rock
of cliff walls outside the desert, lunar, Martian and fungal families also weathers
by its height on the wall: a bleached rim, upright water streaks on its steep faces
(about .6 by 6 m, in the rock maps' side projections, mipmapped) running down from
the top, and a
darker lower part towards the foot. Earth banks keep their own colour. Slope
geology, the source textures and loose sand's tile-cover behaviour remain intact.
The strength is a shader uniform, so it needs no terrain rebuild. It does not depend
on combat history.
Desert's maximum recess darkening is 20% before field/detail modulation. Snow's
base maps have shallow irregular crust and fine grains; its cool compaction response
reaches 16% in the red channel before modulation. Pigment changes multiply the source
colour to retain its grain. Grass and tropical wear also reveal existing soil
through the cover, while worn fungal colonies reveal existing mauve tissue.
These are art-directed surface responses, not erosion simulation or measured scans.

| Ground family | Recess treatment | Raised-surface treatment |
| --- | --- | --- |
| Grass | Worn turf exposes soil | Warm, dry grass tips |
| Dirt | More pronounced compacted soil pockets | Pale, crumbling grains |
| Sand tile cover | No ambient wear | No ambient wear; exposed substrate retains its own response |
| Rock | More pronounced mineral fissures | Clearer abraded edges |
| Concrete ground | Restrained grime in the existing pores | Original aggregate; no artificial bright crest outlines |
| Snow | Irregular grey-blue compaction in granular crust | Restrained cool grain highlights; no repeated waves |
| Lunar | Neutral grey regolith, darker in its pockets | Pitted mineral rims; no wind/water treatment |
| Fungus | Worn colonies reveal mauve tissue | Raised skin retains the source's mauve/cyan hues |
| Desert | Soft sandstone varnish in recesses | Restrained abrasion on rock plates |
| Mars | Rust-coloured dust pockets | Lighter mineral ridges |
| Volcano | Cold basalt pores under a film of pale ash that lifts the whole ground | Slightly cooler exposed edges |
| Tropical | Worn organic cover exposes soil | Warm dry litter highlights, the fallen leaves' shine held back so they do not speckle from above; broad patches lean to moss or to dry litter, bare rock and fallen stone to neither |

These responses use the **final** material blend weights, including authored
mixtures and windows through sand onto the substrate. A material boundary does
not choose weathering from a hex's nominal family. Sand is a tile cover over the
theme, not a theme; its existing capture preserves the underlying material and
biome. It contributes zero ambient pigment. Only exposed substrate can weather.
Concrete ground reuses its sampled height instead of a constant midpoint and
uses the existing translated sampling helper to reduce fixed-pattern repetition;
colour and normals share that projection and the previous two-sample budget.
Its ambient grime uses cavity detail rather than exaggerating the shallow float
finish's height into a pattern of bright, apparently raised islands.
Relief and world fields are evaluated once. Blending the pigment responses adds
arithmetic; organic wear can also sample existing soil/tissue maps where it
reveals those materials. No textures, geometry or draw calls are added. Wear and
worn organic cover show at every zoom, from the filtered height, cavity and normal.
Intermediate intensities can change which existing maps contribute to a blend;
unchanged draw counts alone do not establish identical GPU time.
Existing field, mud, marsh, quicksand and tundra overlays retain their own maps;
they inherit the ground-family response, with damp ground reducing dry wear and
wetland pools suppressing it. Submerged beds and active magma/cooling-crust
materials omit the pigment effect. Pigment wear applies to sculpted ground tops and
the level toe and lip of natural banks, fading as they steepen, so a bank meets its
foot in the same worn tone (the moss of tropical ground holds on to banks up to some 50 degrees); the mineral finish of the
level ground likewise fades in over a bank as it flattens out; cover erosion shares the natural top/slope material mix so the rim contact stays
continuous. The control does not affect separately drawn roads, buildings,
vegetation or units.

<a id="combat-scars"></a>

`GpuGroundDamage.COMBAT_SCARS` (also default `true`) controls runtime combat marks.
Their shared terrain/grass mask sampling lives in `terrain-damage-mask.glsl`,
with the material response of ground and walls in `scar-material.glsl`. Combat marks use
the attack effects' captured endpoints and contact times, then sparse,
mipmapped image tiles sampled in the existing sculpted-ground pass. They change
colour, roughness and lighting normals, not geometry or game rules. Their stronger
scorch/chip response is applied after natural weathering; ambient style does not
alter scar strength or the amount of attack history. Scar history is cosmetic
render-thread state, not game state: a new board or a change of its dimensions or
geometry scale clears it, while camera changes, chunk rebuilds and detail changes
keep it.

Scar sizes use `ResolvedAttack.Shot.damagePerHit`, captured from the weapon and
its ammunition before playback: nominal beam/round damage, damage per individual
missile, or artillery shell damage. This excludes hit-dependent and target-specific
damage modifiers; variable-range weapons use their nominal close-range value.
Special munition adjustments applied by attack handlers are not recalculated here.
Missile rack size controls projectile count independently, including one projectile
for large missiles and missile artillery. For scar sizing, damage has a minimum of
1, including zero-damage weapons. The base visible span is `3 * sqrt(damage)`
metres for gouge length and burn width.
Gouges use a consistent 4:1 canvas; their perpendicular variants have a
diameter of 40% of the gouge's length. Doubling damage doubles footprint area
for these shapes. Missile/artillery blast and plasma splash diameter instead follows
`2.7 * damage^0.4634086426` metres: one smooth power curve through 2.7 metres
at 1 damage and 12 metres at 25 damage. SRMs leave 3.7-metre marks;
Thunderbolt 5/10/15/20 leave 5.7/7.8/9.5/10.8-metre marks.
Artillery uses the blast shape even with a bullet
emitter. Flame ground impacts leave singed patches at a fixed 90% opacity;
damage changes their size only. They have no glass or excavated relief, and the
game still owns terrain fire. Rack size never enlarges an individual scar.

Laser gouges have a smoother vitrified core. PPCs use a more fractured fused
texture with the same dimensions at equal damage. Scar style
uses the captured `F_PPC` flag even when a model supplies a generic emitter.
Plasma (`F_PLASMA` or `F_PLASMA_MFUK`) leaves an irregular melted splash with a
charred fringe, minimal ejecta and shallower relief. Its diameter uses the same
damage curve as missile and artillery blasts, with a 7.8-metre mark at 10 damage.
Its identity is captured in the resolved shot and retained by playback; this does
not change the projectile animation. The Clan Plasma Cannon's variable damage
falls back to its zero-damage ammo, so its scar uses the one-damage minimum rather
than inventing damage from target-dependent heat or damage rolls.
Ballistic furrows have coarse disturbed-soil patches and remain matte.
The shared length scale gives an AC/20 a 13.4-metre gouge, a PPC 9.5 metres,
and an eight-damage Large Laser 8.5 metres. Shape artwork does not supply hidden
weapon-specific size multipliers.
Lasers, PPCs and ballistics use their authored round variants when the shot lies
within 45 degrees of the receiving triangle's normal, including the boundary.
The triangle comes from the existing contact check. A squared dot-product test
selects the shape once per impact, without normalization, trigonometry or a new
ray cast. Shallower shots keep the gouge. Perpendicular blast diameter is 40% of
gouge length: AC/20 is 5.4 metres across, PPC 3.8 metres,
and Large Laser 3.4 metres. Both forms retain the same material response.
Missed beams and all projectile families also stop at their first cliff or opaque
structure contact. Straight projectiles check one bounded segment; missiles and
arcing shots check 32 segments of their existing flight curve once at emission.
The captured contact supplies the position, direction, material and arrival time
for the flight, impact effect and scar. Authorized unit hits and game damage
results are unchanged.
Scars retain the receiving terrain's grain and normal detail. Authored luminance
modulates that material rather than replacing it with an opaque gray picture;
grass exposes its existing soil colour map at the soil's own metre scale, by the share of
turf still visible under gravel and worn soil. This adds one texture read for damaged
grass fragments, using the existing terrain sampler.
A packed RGBA mask holds coverage, premultiplied authored luminance, vitrification and
height. The height is signed around half of the coverage and spans half a metre either way.
Fragments inside a mark read the mask twice more and light the pits, rims, furrows and
thrown clods from its slope; every other fragment keeps its single read. Glass reads its
neighbours farther apart, as its highlights would show the steps of an eight-bit height.
The relief casts no shadow, so its tilt is limited by how directly the sun reaches the
surface: grazing light would otherwise only brighten it, and rims on banks would glow.
Impacts never excavate terrain geometry.
The materials live in `mm-data/data/models/board/textures/terrain/damage/`: laser, PPC and
ballistic gouges and round variants, missile/artillery blasts, burns and plasma splashes,
all procedural Material Maker graphs. Each holds four variants of its mark in 512-square
maps, two by two or one above another for gouges. The attack's result picks the variant,
the mirroring and, for round marks, the turn, so every client shows the same mark.
Alpha is coverage, gray is brightness, the heightmap is relief and the ORM's roughness is glass.
A mark of 1.9 metres' radius has its material's own proportions; relief grows with the square
root of the radius, so missile pocks stay steep and a Long Tom leaves a wide, shallow bowl.
The brushes are decoded on the common pool when a board is set up and retained as CPU mip
chains, so the first shot of a weapon does not wait for its artwork on the render thread.
Stamping selects a filtered level for the projected footprint and bilinearly samples
the art. Ground stamping adds no GPU sampler or draw pass.
Missing artwork logs a warning and skips that style. All decoded images
are owned and disposed by the ground-damage renderer. The art directory's README
documents editing and reload.
Vertical scars use cached patches clipped from the installed receiving triangles,
including deformed cliffs and opaque model walls. Each patch retains the original
material, UVs and vertex attributes, and adds its image-layer coordinates. A small
surface offset prevents depth fighting. The receiver's own program draws its patches
(a per-draw uniform, `u_surfaceScar`), with the shared scar material response; empty
mask fragments end with alpha 0 under the patch's blending, and patches write no depth.
Patches share the existing page batching, including in perspective view, and are
drawn after opaque receivers. Further hits on the same area repaint its image;
they do not add meshes or draw calls. Detail replacement rebuilds patches from
the newly installed geometry without repainting the images. Trees, scatter and
transparent surfaces are excluded. At most two queued wall impacts are projected
per frame; settled frames do no projection or image upload.
The native wall review exercises PPC gouges and round impacts, AC/20, Long Tom,
plasma and flames on a sculpted cliff. It also checks a building wall in both
camera projections, fading the building around a unit and back, a rebuilt cliff, and
40 repeated hits with unchanged patch triangle and draw-call counts. Stamping
reads and blends the existing CPU pixel buffers directly; no extra image copy is
kept. First impacts in new areas still pay for projection, mesh and image uploads
and possible array growth; the per-frame queue bound is not a millisecond budget.

Each image tile covers eight metres at 30 texels per metre: a 240-square interior
with eight border pixels on every side, stored in a 256-square texture-array layer.
Adjacent tiles rasterize their overlapping borders at identical world positions.
The shared shader uses explicit gradients before selecting a layer, avoiding mip
selection discontinuities at tile edges. A compact directory uses one RGBA texel
per possible tile, stored in the same array; empty entries return no damage.
Image layers are allocated only around impacts, so a 50-by-700 board retains the
same local detail as a small board. Terrain fragments and grass vertices each
read a directory entry and, when present, its image layer using one sampler.

Only changed image tiles and their mipmaps are uploaded during normal updates.
A reusable 85 KiB scratch chain averages premultiplied texels; no whole-array mip
rebuild runs on a new hit. Array capacity grows geometrically, re-uploading existing
marks when it grows. Settled frames and camera changes do no raster or upload work.
Each allocated image tile needs 256 KiB of CPU storage and roughly
341 KiB on the GPU including mipmaps; spare array capacity also consumes GPU memory.
The GPU's texture-array layer limit bounds history: at that limit, existing marks
remain, but new areas cannot receive image tiles. Storage and update cost therefore
depend on damaged area, not only board dimensions. These masks are combat-only;
terrain weathering and authored board decorations use their existing resources.

Scar coverage removes grass blades by their roots in the grass vertex shader and
replaces turf colour with exposed soil. This shares the mask lookup above,
without rebuilding vegetation meshes or allocating another
texture. Coverage is complete in the core and thins grass across the ejecta fringe,
whose material and normal response blend through exposed soil into the existing turf.
Ejecta fades outwards from the core without a solid outer ring; surviving edge blades
are shorter and browned. Turning
off combat scars restores both turf and blades. Trees, bushes and crop meshes are
unaffected. Native regression checks cover clearing, surviving surrounding grass,
restoration and unchanged receiving geometry; this change has no isolated timing
measurement yet.

Ground vertices shared with a sculpted cliff foot use zero foot distance, so debris
coverage continues across that contact despite the displaced outline.
Plateau vertices at the sculpted rim likewise use zero rim distance. Measuring those
vertices against the approximate lattice segment instead could move the cover contact
several metres away. Sand and snow expose irregular rock shoulders across that
shared crest through the existing material roles; open flats retain their cover.
Corner relief fades over the tangent space left by both transition bands and rounded
corners. Using the original edge length let adjacent columns reverse into a hanging
strip in Mines 1; the corrected fade keeps the shared endpoints and triangle count.

Natural hex transitions reserve room on each side of a step for the slope or cliff and its foot: 4 metres a side by
default (`BoardRelief.TRANSITION`). Rock relief stops where the slope alone has taken all of a corner's room. Near a
corner of three levels a step's light turns to the ground's as the lower steps' beside it does (`besideBank`), or the
two would meet in a crease. `stepTone` (`terrain-ground-color.glsl`) darkens the whole slope by about a quarter, turf by
a third, against the level ground above and below and bleaches parts of a thin band along its crest, a broader and
stronger one on bare mineral ground, where no turf marks the edge of a step that faces away. The tone is the same all round, so a step also reads where the sun shines on it and light alone would leave it like the tops. It follows
the step's own rise, so the level ground at its foot carries no dark halo. Steep walls keep their own tone.

A slope is a few large facets under smooth normals. Whatever changes along it (tone, cover, the strength of the fine
relief, reflections) follows the smooth normal, or its facets show as polygons. Facets that stand edge-on to the sun
would also print the shadow map's own depth steps on themselves, so sculpted ground looks its shadow up to three texels
beside its surface there (`edgeOnShift`, `visibility.glsl`). Choosing that shift by facet cuts the shade along their
edges and leaves a bright rim at a hill's foot. Only the projection of the maps still follows the facet, as they would
stretch otherwise. Dry earth is composed once for each side it is seen from (`sampleDesert`), so its crust and pebbles
carry on down a slope at their own size.

A board file can tint its ground (`BoardTint`, [Board2](board2-format.md)). `tintedGround` multiplies the finished
natural ground by the tint's linear colour over middle grey, so `#808080` changes nothing. Rock faces and loose stones
take four fifths of it (`ROCK_TINT`): bare rock is a little less stained than the soil on it. Turf takes it with its ground;
crops, reeds, trees, roads, paving and buildings keep their own colours. The Classic artwork is not tinted.

Slopes and cliffs never look alike, because the difference matters in play. A step of three levels or more, or one with
the cliff-top flag, is a cliff. A lower one is a slope of loose ground from rim to foot, and no rock breaks
through it: on grass, only patches of bare earth do. Rock ledges in slopes of two levels were tried and removed, as
testers disliked them. The Realistic outline still forms its own rock there. The taller a cliff, up to three levels, the farther its face leans back below the rim (`upperRetreat`,
`BoardRelief`), so its rock also shows from straight above. An upright face would be a thin line there, fainter than a
grassy step. Beside water and paving, and between a road above and one below, it stays upright (`Corner.open`): their
outlines are fixed, and a narrow top has no room for it.

Sand, snow and moon dust lie over a cliff's rock in its own hollows first (`sandedStone`, `terrain-cliff.glsl`). The heights of
the scans lie differently high, so each is centred on its mean, which the last mip holds (`rockRelief`,
`board-fields.glsl`). The backs of low ledges carry a dusting of snow rather than a closed cover, which would read as
holes in the rock. On a snowy cliff the smoothed face decides what stays bare (`preparePalette`, `mesh.frag`), so snow
buries the thin splinters on its gentle parts. On a desert floor, loose sand ends within about two metres of a foot, or a
single hex between slopes would lose its cracked ground. The cracked plates run on over a rim and break up down the
slope in tongues of different length (`bankDeposits`). A strip of sand or a bleached lip along the rim framed the ground
above it, so only a cliff has one.

Solid stone meets loose ground in a ragged edge (`brokenShare` in `board-fields.glsl`), not in a slow change of share:
exposed rock on a bank, another ground piled against a rock wall, and beach sand at a cliff's foot. On sand, rock, lunar
and arid ground the steepness of a bank of up to two levels decides what it shows: solid stone where it is steep, loose
ground along its foot and rim and on gentle banks. Roads, buildings and special artwork have additional boundary constraints.
An explicit `cliff_top` exit on the higher hex selects the cliff profile even for a
one- or two-level drop. Natural cliffs expose rock; constructed cliffs remain concrete.
Only the marked directions change;
the real rim and foot elevations stay fixed. The captured exit mask participates
in terrain, support and picking cache invalidation, including neighbouring shores.
When altering these controls, follow `BoardRelief.stepRoom`, corner/edge sampling,
surface construction and bounds together.

### The Realistic hill outline

`Hill outlines: Realistic` (`BoardRelief.StepOutline.REALISTIC`) lets natural ground leave its hexes. `BoardLandform` is
one height field over the whole board, in metres. Every level has its own contour, where a kernel over the hexes at or
above that level falls to one half. The contours are bent as far as each ground's wind and water would bend them (`Form`,
one row per surface). Contours that keep apart make banks and hillsides, contours that run together a cliff over its
scree, with benches where whole series of beds have worn back. A cliff needs a run of steep edges and dies out over the
last of them; one steep edge by itself stays a bank unless it is very high. The rock stands out by the same `profile` as
the other outlines' cliffs, over larger masses of its own (`BoardLandform.masses`). Slopes carry furrows, sand its dunes
and airless ground its impacts. Blocks lie below the cliffs and on their benches (`BoardRelief.fallen`).

Only the look changes. Every centre keeps the hex's level and a calm patch for the unit on it, and picking, supports,
plants and hex lines follow the finished faces as before. A hex is free when nothing is fitted to its ground: water,
paving, structures, bridges, portals, pits and fortified positions keep their usual ground and edges, and the free ground
comes down to those edges (`BoardRelief.free`). Where a fitted slope ends at a corner beside free ground, the free ground starts with
that corner's own profile and lets go of it within eight metres (`BoardLandform.End`). Roads on natural ground run
through free hexes. Slopes keep 12 metres clear of a road's middle and cross a climbing road where it has their height, so
the road's banks only trim the ground (`BoardRoadBank`). A cliff keeps clear of the eight metres that carry the carriageway
and its shoulder, with its rim above a road as with its foot beside one, however far below the ground on its other side
lies (`carried` and `cleared` in `BoardLandform.at`); a road that climbs out of fitted ground gets the same under its end.
Where that leaves a cliff less room than it needs, it stands steeper and loses its benches. A road that ramps down to
fitted ground is crossed by the slopes that lead there at its own height as well, so its ramp stands on ground up to the
hex's edge. `BoardRoadCut` opens level ground over a road only, never a slope that passes under it. The swell of
level ground ends 14 metres before anything fitted, whose ground has to stay flat.

`BoardLandformMesh` cuts a hex into six triangles from its centre and halves edges until they follow the ground. Whether
an edge is halved depends on that edge alone, so two hexes agree on their common side whatever else they hold. Sides
at a chunk's border are sampled as at full detail on both sides. An edit reaches three hexes (`TerrainEdits.editReach`).
A side on fitted ground moves the points inside the hex along with it, but only as far as a bank goes: beside a cliff,
whose foot can lie many metres lower, the ground inside stays where the landform has it (`BoardLandformMesh.far`).
The rock shifts the ground sideways, so it fades out on narrow ridges, beside fitted ground and at the board's edge, where
two faces would run through each other. Where the mesh still folds or hangs over far, the points of those faces take the
shift of their neighbours (`BoardLandformMesh.unfold`). A few faces per board can still cross inside a cliff.

## Authored scorched ground

The editor's **Scorched ground** card stores one appearance on each hex: Singed
(.15), Charred (.35), Ash (.62), or Glass (1). It changes neither terrain rules nor
height. The sparse damage directory stores authored severity in A and nuclear
severity in B. The upper half of G holds how deep fuel-air rounds have charred the ground, the rest of R and G the
layer of the marks. Authored severities feather across hex boundaries over roughly
16 metres, written into the existing eight-metre directory cells when an edit
changes the field. Equal neighbouring severities stay constant. Shading uses the
stronger of authored and nuclear severity; burnt fuel lies over an authored scorch that is no deeper than its own. Disabling combat scars does not hide authored scorch. Erasing
the appearance clears A without erasing combat history.

Scorched hexes lose decorative props, traffic controls, all placed decals and ground scatter.
This uses the shared scorch presentation for authored and nuclear scorch, plus the actual painted footprint of
ordinary combat scars. Removing a decal also removes its projections into neighbouring hexes. Unaffected hexes
keep their decorations; surviving game terrain and structures remain authoritative. Erasing authored scorch in
the editor restores the original decorations when no combat scar remains.

All decals use native `BoardDecoration` objects, including those converted from old maps. The obsolete raster
decal overlay, its scene fields, atlas entries and opacity fallback have been removed. Classic terrain sprites
such as rubble and geysers remain terrain artwork; they are separate from placed decals.

The [ground-scorch project](../../mm-data/tools/materials/terrain/surfaces/ground-scorch/ground-scorch.ptex)
defines where soil, cinders, ash and fused material lie within a 64 m span.
Its `preview_s` control changes only the preview. The severity at draw time comes from the
board. [Scorch detail](../../mm-data/tools/materials/terrain/surfaces/scorch-detail/scorch-detail.ptex)
adds the one-metre surface of [Burned Ground 01](https://polyhaven.com/a/burned_ground_01).
Its original colour, occlusion and normal detail fade between 5.5 and 20 cm per pixel.

`VulkanScene` supplies both layers when the board needs them. In `mesh.frag`, colour/height
and the matching finish sample the same world-space projections. The finish provides
occlusion, roughness and normal XY. The shader rotates the normal gradients with each
projection, weights roughness in squared space and reconstructs the normal. On steep faces
the shader fades to the average burn response to avoid stretching horizontal deposits.
`scorched()` in `terrain-damage-mask.glsl` determines the coverage and pigment at a given
severity. The result is applied before rain, grid lines and elevation grading.

### What a nuclear strike leaves

Where the nuclear severity is the strongest, `struck()` chars the ground in place of that one burnt brown: the ground keeps
its own light and dark, loses its colour, and burns more or less deep; pale ash lies on it, and towards the rim it is only
dusted. Turf that is no more than singed is dull straw and brown there: it has lost its blades, and bare it would be brighter
than the meadow around it. `blastLay()` says where: patches of every size from a hundred metres to grit, with a faint, broken trace of the way
from ground zero in some sectors only. `strikeAt()` (`terrain-shocks.glsl`) gives that way and the share of the strike that
burnt a point the hardest. It reads the four shock slots: live fronts first, then the last strikes that
`GpuGroundDamage.strikes()` keeps. The plume of fallout downwind and the lighter ground behind houses, woods and drops
(`GpuGroundDamage.shade()`) are part of the severity itself, written once per strike. Everything that stands there loses its
colour and turns dull and black (`charred()`), darkest towards the blast, with dust on its flat tops. Paint on the ground
fades in `glass.frag`. Water takes the same share as silt and an ash film (`strikeMurk()` in `water.frag`) and is clear again
at the rim. None of it is saved: it comes with the strike's animation, as the nuclear severity itself does. With no strike on
the board each of these places costs one comparison. Dust and ash lie on what is flat: steep faces and loose stones keep the bare soot.
The day light of a game is a morning sun 26 to 44 degrees up; judge the scorch in that one, as a high sun leaves the visible
sides of stones and walls in the shade.

Some patches smoulder on after a strike, by the age of its dust marker. `smoulder()` is added after the ground store, or a
fading glow would keep half the scorch out of it. Painted glass is always cold.

The wrecks of buildings on such ground come in four shapes per kit, turned by the hex (`BuildingRubble.turn()`). They are made
ahead on the terrain workers and kept when a preparation is cancelled: one strike can break hundreds of buildings, and
the flash waits for the new ground.
A later nuke still restarts that shared clock. Any authored or nuclear scorch
clears grass blades, a bank's rim blades included. Both also remove
decorative grass and shrub scatter through the existing chunk rebuild. Affected
presentation tiles also set the existing barren bit so independently generated
field bushes cannot replace removed scatter; authoritative terrain is unchanged. Baked
scatter is removed across each touched hex; blades follow the precise
mask. Rocks remain. Woods and jungle follow authoritative terrain conversion;
biome crops and reeds retain their existing behavior.
There is one appended material layer and one uniform, with no new sampler or
shader variant. Zero severity leaves the original material unchanged. Scorched
boards add four directory reads per receiving fragment, then four material samples
on affected tops; performance is checked separately on Iris Xe.

### What a fuel-air round leaves

One burnt patch over its whole blast area, darkest in the middle and thinner outwards until the ground shows through, with an
uneven rim. `GpuGroundDamage.burn()` writes how deep into the damage directory, hex by hex as the marks of the round land, from
the distance to the landing hex and a noise fixed to the world: the hexes fit together whatever the order, and no texel is
painted. They burn one after another under the flames (`FUEL_AIR_CHAR_STEP`), as each frame computes the ground anew that has
just changed. In thin air it is lighter.

The fire lasts for seconds: it darkens the ground's own material and leaves its grain and relief. `fuelBurnt()` in
`terrain-damage-mask.glsl` tells how far the ground is charred, how far the heat has dried what grows there and how black it is,
with black cores and thinner places at two to eight metres and islands the fire has left out; `fuelCharred()` turns that into
colour. Along every border, round the islands too, grass becomes straw over a few metres, then brown, then charred tufts with
some pale ash; the planted blades follow
(`terrain-grass.glsl`): dry in the band, a quarter of them left as black stubble inside. Sand, rock and paving take stains of
soot between which their own colour stays. Snow melts instead and shows dark wet ground with a ragged edge, drawn with `struck()`
at a third of a strike's severity. The hex lines also take from the sheen of charred ground, or they would not show there. A
fuel-air round does not count as a nuclear scorch: nothing smoulders, trees
and walls keep their colour, and where a strike has burnt the ground deeper only the strike shows.

## Shores, ramps and support

Water geometry also participates in canonical corners and cliffs. `BoardSurface`
owns the bank/bed and water surface; `BoardRelief.bank` connects the shoreline to the
shared terrain boundary. Water-to-water drops keep the seam needed by the falling
surface. A land-to-bed difference includes the water depth when deciding whether the
bank behaves like a small slope or a taller cliff.

Open-water banks and beds use one sampled material field across every natural
sector. A water hex's authored ground mixture must not consume its bank faces in
the ordinary land-material pass. Adjacent water hexes at the same surface level
blend their bank/bed fields at their shared edges, avoiding triangular underwater
wedges. Bank coverage references the water column's surface elevation, so increasing
the water depth cannot discard the neighboring land cover. Higher banks and cliffs
continue their land material below the waterline. Protected road, concrete
and frozen banks retain their existing boundaries; geometry and picking are unchanged.

Road approaches change the finished surface, not just its texture: reserved road ground replaces the
relief beneath it, and the rest of a roadside slope keeps its native relief. See [roads](gpu-roads.md) and
[water](gpu-water.md) for their connection rules.

Trees, rocks, vegetation and units must sample the installed finished surface.
Dressing such as a tree pit can be drawn/picked with the ground without raising the
support height. Field stones, shrubs and tree-pit kerbs seat against TOP faces, so other
dressing cannot raise them. Eight-triangle field stones stay on full and medium terrain.
The baked scatter batch uses its largest individual piece for screen and shadow culling.
[Small shrubs](../../mm-data/data/models/board/README.md#rock-and-scatter-meshes) use the same
three meshes as captured bushes. Each switches by its own projected diameter at 20 and 8 pixels
and fades out around 2.5 pixels, with 10% hysteresis. When the ground changes detail beneath
unchanged placements, the stand keeps its current meshes and any dissolves in progress.

Cosmetic cover gathers in patches a few hexes across with open ground between them (`BoardScatter.patch`, averaging 1
over a board), plants and loose stones in places of their own. Within a hex it is one loose group: the largest piece in
the middle, smaller ones round it, all between the unit's anchor and the hex's edge. A meadow mixes a dry bush among
every four. Stones take the ground they lie on: caps of snow on snow (`stoneWeathering`), and pale dust on the Moon, where
a loose fragment is about twice as bright as the wall it broke from. Granite field stones weather a fifth to two thirds
paler than a broken face (`VulkanStone`). Buildings on a snow hex, or anywhere on a board that is more than half snow,
carry patchy snow on their flat and gently sloping faces (`settledSnow`, `mesh.frag`; `VulkanScene.prop` tags them).

Cosmetic scatter clears the selected authored footprints of buildings, tanks and solid
props on its own and adjacent hexes, including the scatter's full radius. Projected
triangles retain courtyards and gaps; offset props use conservative vertical bounds
without building a second terrain surface. Reloading assets clears the CPU footprint
cache. Positive-depth water and volcanic liquids reject decorative scatter before
loading its kits. Depth-zero shallows permit only visible placements above the water;
the board's explicit Rough terrain remains separate from this cosmetic rule.

## Material roles and textures

`BoardScene.Surface` lists the material names for each family. `VulkanScene` binds the
surfaces in the board's palette. The projects live in `mm-data/tools/materials`, and the game
loads the descriptors and PNGs from `mm-data/data/models/board/textures`. Use the
[shared](../../mm-data/tools/materials/COMMON.md), [Enhanced](../../mm-data/tools/materials/ENHANCED.md)
and [Classic](../../mm-data/tools/materials/CLASSIC.md) lists to find each resource.

The nine natural families with a basin floor change cover below level zero.
`sunkenShare` in `terrain-weathering.glsl` varies the contour in world space, fully
covering flat ground by level −1. Steep banks and walls keep their own surfaces.
Sand, snow and concrete retain their top layer. The change to a floor does not
move the supporting mesh or the hex outline.

Each migrated graph references its installed supplier images. Use the MegaMek Material
Maker native MCP to save and export the descriptor only. The [source register](../../mm-data/tools/materials/originals.json)
records the files and supplier dimensions. The game reads the board span from
`materials.json` independently of the source image resolution. Gradle stages those same
bytes into `megamek/data`. `GpuMaterialMaps` builds the GPU colour, height, normal and
finish layers in memory. See [board materials](gpu-board-materials.md) for channel layout.

Concrete planting pits have their own one-metre wood-chip surface within a concrete kerb.
On the Moon, `lunar-ground` is gritty regolith, `lunar-floor` the finer dust of low plains, `lunar-debris` adds broken
stone and `lunar-cliff` wraps the walls in broad, worn masses with few cracks. All of it is neutral grey: the shader keeps
the brightness of the photographs and drops their colour. Boulders and loose stones wear the wall's rock too, pale with dust and most of
all on top (`stoneWeathering`, `mesh.frag`). `BoardLunar` builds impact bowls with concentric
rings whose detail depends on the mesh level: up to nine to a hex, most of them small, crowded in some hexes and absent
from others. The Realistic hill outline has impacts of its own (`BoardLandform`), which cross hexes. The ring vertices carry the original plateau
height. Only those vertices drive the ejecta tint in `board-fields.glsl`. Ordinary slopes
and scree keep their base response. The same dust lies on plains, slopes and bare rock, so no slope ends in a darker
band where it meets the plain (`mesh.frag`). The hex perimeter, board level and unit anchor stay fixed.

`terrain-patches.glsl` overlaps three projections on a triangular grid in world space.
At an edge the two surviving projections agree on both sides. A noise field varies the
boundaries while leaving stones and stems in each image at their original proportions.
Each projection uses the same translation and rotation for colour, height and finish.
Its UV derivatives follow the rotation, and its normal gradient turns back into the
common tangent frame. The sand projections share a prevailing wind direction.
The pattern crosses hex boundaries and remains fixed as the camera moves.

Terrain surface names combine the family with the role. The top uses `ground`, the basin uses
`floor`, loose deposits use `debris`, and steeper features use `bank`, `cap` or `cliff`.

`temperate-cliff` is shared by grassland, dirt, rock, concrete, snow and tropical terrain.
Sand and desert use `arid-cliff`. The desert rim exposes pale sandstone slabs
where the sand thins out. The face material and cap can have different sources. Boulders and loose stones always wear
the wall material of their ground (`BoardScene.Surface.wallMaterial`), since they broke from it. The volcanic wall uses
the broad columns of a marble cliff at 20 m, tinted to basalt, and the rim uses pitted stone. Lunar dust, sand and rock each have
separate ground maps. See [lighting and inspection](#lighting-grading-and-inspection) for the visual checks.

`mesh.frag`, `board-fields.glsl` and the terrain helpers share projections and material
weights for colour, normal, occlusion and roughness. Cross-family contacts are described in
[terrain contacts](gpu-terrain-contacts.md).

For a change in silhouette or support, edit CPU geometry. For grain, wet response,
material breakup or per-level color grade, edit the relevant material helper and its
maps. Editing a normal map will not correct a geometric seam.

### Physical texture scale

`BoardRelief.metres` defines 30 metres across a hex. Sculpt UVs are world positions
divided by the repeat in the asset manifest; walls and banks blend ground and vertical
projections at the same physical scale. No UV origin or fixed repetition count is
assigned per hex. A material can span several source windows within a hex without
restarting at its edges. Window blending breaks up recognisable repetitions.

The sculpted soil pass blends cover, mantle, exposed bedrock and debris according to
slope, altitude and distance to the rim and foot. The same choice drives the finish
and lighting. Cliff side projections preserve the height of the bedding around a corner.

Stone fallen from a rock wall covers the whole mound against it (`fallenStone` and `talusReach` in
`terrain-cliff.glsl`). On level ground it runs out in fans up to 10.5 m long, dense at the wall and thinning to single
blocks. Its edge follows whole stones by the material's height map (`screeShare`), here and where two photo patches
meet (`patchBlocks`), so no stone is half transparent. The fan's length depends on the wall's height: level ground and
shores carry the height of their nearest step beside its distance (`VulkanScene.groundTag`, `shoreTag`). A point nearer
the rim of the next step knows only that step, so the stone ends before it gets that far. `screePigment` takes the
stones towards the wall's grey, because the source photograph also shows leaves and weeds that would be metres wide.
Turf carries no painted stones (`bankScatter`), only modelled ones. Earth banks, desert, Mars, volcano and Fungus keep their own deposits. The wall darkens where it goes into its scree.
The ground beneath worn turf opens onto soil. The fungal tint and emission depend
on the surviving colony share. Refer to the manifest for the complete list of spans.

Lichen on a cliff grows in blotches of a few decimetres to metres, mostly in recesses and near the foot
(`weatherCliff`); following the mesh's slope it would outline the facets. Boulders on a rim rest on their broad side,
rooted in the ground behind the lip, so that no round underside hangs over the edge (`BoardRelief.rocks`). A boulder is
an instance of its shape (`BoardRelief.Boulder`, `VulkanBoulder`), not part of the ground's mesh: `BoardSurface.solid()`
and `groundFaces()` add its faces to the ground's for whatever stands, walks or aims there.

| Material | Base source span in metres |
| --- | --- |
| Every ground, debris, bank, cliff and cap map not listed below | 12 |
| Cast concrete wall map | 12; panel joints have their own constructed dimensions |
| Fungal ground / fungal floor / rock floor | 22 / 24 / 24 |
| Tundra ground dry / wet / mat / crust | 48 / 48 / 24 / 28 |
| Tree-pit mulch / mud / ground scorch / scorch detail | 1 / 16 / 64 / 1 |
| Concrete ground | 4 |
| Loose arid stone / colony road slabs | 2.6 / 10.8 |
| Temperate / lunar / volcanic cliff | 12.66 / 14 / 20 |
| Lunar ground and floor / lunar debris / temperate debris | 8 / 6 / 5 |
| Wetland earth | 9; the shared earth map sampled at 45% of its 20 m source span |
| Road and bridge deck maps | 6 for the ordinary repeat of one legacy detail unit |
| Ice / solid volcanic crust / flowing lava | 24 / 12 / 24 |

Fungal material roles and their mushroom effects are described in [fungal terrain](gpu-fungus.md).

The legacy `detailMetres` helper uses a different unit: one is six physical metres.
Road and bridge deck projections agree in that convention; new geological materials
use physical metres. Ice uses its own moving projections and crack mask.
The crust shader samples cooled plates with a continuous domain bend. The highest
surviving plate hides fissures below it at a projection boundary. Heat and glow read
different height ranges from the original displacement map. The original melt has
its own moving coordinates, emission and coverage maps. See the [lava inputs](gpu-board-materials.md#shadermaterials).

## Lighting, grading and inspection

`BoardAtmosphere` supplies linear light. Lit shaders decode albedo, apply the common
sky/direct/ground-bounce model and encode display color once. The ground's share of the light takes the
reflectance of the family it shades (`GROUND_REFLECTANCE`, after the mean of the installed grounds, dark ones raised to about a sixth): cliffs and loose
stones turn warm above sand and bright above snow. Models outside the terrain path keep a grey of 20%.
`light-model.glsl`, `surface-lighting.glsl` and `surface-shading.glsl` are shared by terrain and other lit
surfaces; introducing a terrain-only light multiplier would make those surfaces disagree.

Per-level grading belongs to the terrain material path and changes continuously down
cliffs. Final exposure and highlight treatment belong to `GpuAtmosphere`'s composite.
Rain response uses the shared surface helpers; snow retains its separate handling.

The normal/relief toggle controls material detail. `GpuBoardTuning` and
`TerrainSettings` carry geometry settings through capture/build/install so displayed
frames do not mix results from different settings.

## Material detail at distance

The ground material does not change its look with zoom: medium and far views show the
close view averaged into their pixels. Nothing fades with distance; texture filtering
(trilinear and anisotropic) does the averaging.

- **Reference.** The close view at `GpuAssets.CLOSE_PIXEL` (0.1 m per pixel) is the
  look every zoom averages. Detail finer than it shades as the close
  view always has: the normals' mean direction and the plain mean roughness.
- **Mips.** The sculpt data array and the magma surface maps build their own mips on the
  decode pool (`GpuAssets.mipmaps`). Up to the level the close view reads they are the plain
  means, normals renormalised. Above it they average that level's unit normals,
  unnormalised, and its roughness as GGX alpha^2, widened by the normals' spread as a von
  Mises-Fisher lobe: alpha^2 += 1 / (2 kappa), with kappa = l (3 - l^2) / (1 - l^2) and l the
  mean normal's length. Each
  surface's finish layer takes its normal layer's spread; mud and scorch also widen the
  roughness in their normal maps.
- **Relief.** A natural surface's normal length is its relief: how well the close view's
  normals under the pixel agree (`normalSpread`: half of one less the filtered read's
  length, an empirical factor fitted on NVIDIA to seven
  materials). Mixing independent reads adds their spreads times their squared weights, so
  the close view's mixed normals agree better than any one map's. The relief takes the
  share of direct sun that facets finer than the pixel turn away (`sunOnRelief`), counted
  from the close view: it enters over the octave above `CLOSE_PIXEL`, where finer reads
  shorten by their filtering alone. The cache fill stores the close view's relief (none),
  so the cached ground's mean normal length alone carries the averaged relief. Other
  surfaces' relief is 1.
- **Skips.** Only look-neutral work is skipped: a parallax move under half a pixel reads
  nothing (magma too), and a role that cannot show through its height blend is not read.
  Procedural fine noise, crop rows, rain and pool ripples and specular antialiasing keep
  their own footprint filtering.

Altered normal maps must change close pixels in every family, crust and lava; dry surfaces must still reflect light.
This establishes the rendering behaviour, not an FPS change; frame times need measurement in the
complete board view.

## Themes and the SAND gameplay treatment

Desert and Mars supply ground and geology. Desert uses compact ochre hardpan,
pale abraded sandstone shoulders and browner exposed faces. Mars has independent
rust-red hardpan and darker iron-rich bedrock maps; it does not darken the dirt theme.
Neither theme implies `Terrains.SAND`.

`BoardSurfaceBlend.capture` derives one shared SAND cover from that gameplay flag.
Its pale sand-ground material is the same in desert, Mars and grassland. The tile
keeps its theme's geology, vegetation selection and coexisting rough/swamp data.
Its palette retains a small share of the substrate. A continuous metre-based field
opens sparse patches through the sand, exposing the substrate's complete material:
turf, stone, earth or the theme's hardpan, including normals, cavity and wet response.
Grass roots use that same field and grow only where enough turf is exposed. Existing
rock scatter and authored Rough features remain in place. Sand stays the dominant
gameplay cue; these openings neither change the board flags nor subdivide the mesh.
Exposed cliffs below the surface deposit regain the theme's rock. Snow, pavement
and magma retain their established material precedence. Buildings block neighbouring
cover without discarding their own authored SAND; water keeps its bed treatment.
Authored `ground_fluff` gradients mix themes (including Desert and Mars), not SAND.

[Ground 079 L](https://ambientcg.com/view?id=Ground079L) supplies the sand grain.
The source spans 12 m. `sandDrifts` in `terrain-beach.glsl` adds broad asymmetric ridges
in world metres. Local variations bend the windward slope and lee. They affect pigment
and surface normal, leaving the flat
mesh at six triangles where no mixed-material boundary requires refinement.

`BoardAridSurfaceTest` covers actual artwork capture of SAND with desert, Mars,
grass/marsh, rough and buildings, the shared grass-root field, plus the flat mesh
budget at all four LODs in grass, dirt, rock, lunar, desert and Mars themes.

## Tundra terrain

`Terrains.TUNDRA` selects a surface-only biome treatment while retaining the theme's
geology and ground mixture. Reference-authored low mats break into exposed substrate:
sage/ochre lichen on ordinary ground, lilac/cyan colonies on Fungus, and mineral
pigments on Mars and Lunar. Meadow blades stop at the shared biome
boundary, where earth tundra's own sward takes over
([grass](gpu-grass-rendering.md#tundra-sward)); existing dry-grass scatter remains available on Grass and Tropical.
Mats continue over slopes between tundra terraces using the same broad contact
stencil as marsh sediment. Isolated banks taper below their rim, and sheer faces
retain exposed geology. Shared material projection carries color and normals over bends:
two translated reads of the top projection, plus one read per side projection in
volcanic programs.

The existing biome snapshot, per-hex texture and nine-hex coverage stencil carry the
tundra mask for both cameras. Four source materials (dry and wet earth-tundra
carpets, fungal colonies and barren mineral crust) occupy four colour/height and
four normal/AO layers of the shared terrain arrays,
with no new sampler or flat-ground geometry. The shader preserves their image
pigments and internal detail rather than thresholding one gray source into flat
colored spots. Theme contacts use the existing material weights.
Concrete keeps its slabs visible between softly keyed sage lichen branches from
the earth source, without the source's soil or tussocks. Water, ice and magma
suppress it; fields, marsh, quicksand and mud keep their biome precedence. Explicit
SAND or SNOW also covers it. A Snow *theme* can show exposed tundra between snow
remnants. None of these appearance choices changes the board's terrain or rules.

The dry carpet uses `tundra-ground` from [Aerial Grass Rock](https://polyhaven.com/a/aerial_grass_rock).
The wetter hollows use `tundra-ground-variant` from [Forest Leaves 02](https://polyhaven.com/a/forest_leaves_02).
Both span 48 m. Their tint, moisture and spread are evaluated in the renderer.
Fungal mats and mineral crusts have their own 24 m and 28 m spans.
`tundraWetness` uses distances to the rim and foot to locate the transition.

Earth tundra's straw grass tussocks grow separately as tufts
of blades with its sward ([grass](gpu-grass-rendering.md#tundra-sward)), as tall as the meadow's tallest blades or a
half more, far below the low woods, so they never read as cover; the Tactical View omits them like the grass. Fungal
mats, mineral crust and pavement lichen grow none. Material Maker projects and
their required source images remain the authoring source of truth.

`BoardTundraTest` checks native capture, theme preservation, precedence, cliff
reach, connected coverage, grass roots and the tussocks.

## Volcano theme

`volcano` selects cool ash-grey ground and blue-grey basalt, independently of the
rust-coloured Mars theme. Explicit magma still selects its own solid crust or
flowing lava; ordinary volcanic rock does not become emissive. Shared SAND keeps
its terrain identity and wave detail, with a grey mineral tint over lunar or
volcanic substrates. The tint follows the existing cover weights at contacts.

`volcano-ground` uses [Rock Ground](https://polyhaven.com/a/rock_ground) for the ash and grit.
`volcano-cap` uses [Pitted mossy rock](https://polyhaven.com/a/rock_pitted_mossy) on the rim.
`volcano-cliff` uses [Marble Cliff 01](https://polyhaven.com/a/marble_cliff_01), tinted to basalt, and also supplies
the loose boulders. `cliffPigment` mutes its rust to a fifth on every bank and wall that shows it.
These three surfaces use the existing world projection, mesh and material detail levels.

Theme variations belong in the shared material/cover system, while SAND, ICE,
pavement and magma keep their gameplay precedence.

`BoardAridSurfaceTest` covers volcanic/lunar SAND capture and the six-triangle flat
mesh at every LOD. Native board captures cover Thunder Rift and Crystalline Canyon.

## Crystals

`tools/board-models/crystal/build_crystals.py` in mm-data builds the shards; the giants follow the clusters printed on the
Crystalline Canyon map. `board-crystal.glsl` traces light through each closed prism. Growth lines run up a shard and healed
cracks lie on ragged sheets inside it, each at its own depth, so both shift behind the facets as the view turns; most
cracks sit near the foot. No light enters through the foot, which stands in the ground (`ruby-transport.glsl`). The stone
is meant to look black: red shows only where light passes through it, and nothing brightens a shard in the shade.

## Ultra-sublevel pits

Presence of `ULTRA_SUBLEVEL`, including `ultra_sublevel:0`, selects a pit in every
theme. Scene capture folds edges toward it into the existing `cliffTopExits` mask;
the normal cliff builder supplies the walls, including one- and two-level drops.
Pit boundaries disable the normal slope/talus transition and pin the cliff foot
to the opening, so there is no textured shelf inside the hex. The shared cliff
shader fades these walls into black with depth; their rock texture and rim still
come from the surrounding theme. Pit corners keep one shared vertical boundary;
all incident walls fade from the same cap height, including mixed-height rims.
Neither the board's elevations nor its gameplay cliff exits are modified.

The opaque black hex cap lies one visual level below the authored sublevel, so
even equal-level neighbours have an exposed rim. `Tile.groundLevel()` is the one
derived height used by the surface and its receiving cliffs. The cap replaces
the ground, relief and vegetation in the sculpted view, seals the sky, and
remains pickable. Tactical View keeps its existing tileset pit artwork at the
authored game elevation. Neighbouring pits at the same level join without an internal wall. Pit
edits invalidate the cap and surrounding cliff geometry.

Scatter cannot land inside the pit opening, including placements owned by neighbouring tiles.
Rim rocks settle fully onto the finished land surface, preserving scatter around
the opening; walls facing the pit do not grow fungal colonies into it.

`BoardUltraSublevelTest` checks zero-valued flags, theme independence, cap closure
and picking at all LODs, forced cliff classification and an unobstructed opening,
closed mixed-height seams and their shading, cache invalidation, live game/map-preview
edits, adjacent pits, and the three pits on Fungal Crevasse.

## Dry surface response

Natural ground, slopes, cliffs and boulders use the existing dielectric lighting
response when dry as well as when wet. Ground cover, soil, debris and exposed
stone blend their roughness with the same weights as their color, normals and
cavity. Cleaner stone faces reflect more than loose grains; fine variation
comes from the already sampled height/cavity channels and fades with material
LOD. These are art-directed estimates, not measured roughness scans.

The shared ground-color function receives the actual rim and foot distances for
its wear and shelter tint at those contacts. Sand and snow
covering a boulder also blend its roughness. No new geometry, texture lookup,
sampler, material batch or shadow pass is introduced. This adds fragment shading
work, so it is not a performance optimization.

Grass blades, a bank's rim blades included, use that same dry/wet dielectric
response at a dry roughness of 0.86. Bark and snow-covered plants also reflect light,
using rough 0.90/0.95 estimates; leaf maps retain their authored roughness, and separately
marked snow surfaces do not gain a rain film. Distant cards retain their combined
leaf/body approximation. These plant responses add no sampler, geometry or pass.

## Plateau weathering

Desert, Mars and volcanic ground expose broad, connected patches of flush stone
through their hardpan or ash. The existing region, broad and fine world fields
control the coverage, with the existing material height blend breaking the
contact. Foot deposits shelter loose cover, and loose ground blown against the foot of a slope thins the stone out there; a thin film of the local ground
material softens exposed horizontal stone. Color, normal, cavity, height and
roughness all use the same final weights. Submerged beds keep their sediment.

Sandstone and basalt caps extend around the rounded crest and fade with its
slope and the existing depth-below-rim field (a variable 1ÃƒÂ¢Ã¢â€šÂ¬Ã¢â‚¬Å“3 metre falloff).
Cap and cliff are treated as two presentations of the same rock: their blended
height competes with hardpan and deposits, then the rock weight is distributed
smoothly between the two maps. This prevents the height competition from
turning the cap/face transition into a sharp cutoff. All material channels use
that distribution. Deep steep faces retain their wall texture, and submerged
sediment still removes the dry cap. Mars uses its own mantle behavior.

Martian ground gets a last coat over ground and cap alike (`marsGround`, `board-fields.glsl`): wind-laid pale dust and
dark basalt sand in patches tens of metres across, both settling around the stones first. It also calms the scan's
stones, which from above repeat as an even speckle. The low floor keeps its own dark gravel.

The three mineral caps use their families' mantle slots: pale sandstone,
salmon Martian plates and cool basalt. Their aligned 512-square color/height and
normal/cavity pairs repeat at 12 metres, with estimated shading relief of 15, 15
and 18 cm. Their six RGBA16F layers of the texture array take about 16 MiB with
mipmaps; they need no extra sampler, draw batch or geometry subdivision.

Dirt and rocky ground expose pale bedrock. Lunar regolith exposes darker stone, paled by the same dust.
Snow retains its cover with exposed scoured shoulders. Where it thins out the stone comes through in flat, angular
blocks along its beds, each bare or covered as a whole (`snowedStone`, `terrain-cliff.glsl`), darker right beside the
snow. The blocks are about three metres long and thin snow lies whole: smaller ones looked like torn paper, and a soft
noise drew drips and flakes like peeling paint. Along the foot of a cliff the snow packs against the rock (`preparePalette`,
`mesh.frag`), or the last steep triangles would stand in it as teeth of bare rock. On level ground the wind works some stretches into drifts and leaves
others smooth, over a longer swell (`snowDrifts`). Fungal lowlands keep
their mauve skin, weathered into violet bedrock; raised cyan crust has separate
colony gaps. Grass and tropical ground keep continuous cover and their native
banks. SAND remains a separate gameplay cover.

## Authoring and related features

Use the [Material Maker guide](../../mm-data/tools/materials/README.md) to inspect sources,
change factors or export a descriptor. Cliffs and caps read the supplier's height, colour,
normal and finish without editing the files.

The [board asset format](../../mm-data/data/models/board/README.md) describes dimensions,
mesh roles and editable sources.


Use the dedicated guides for [rough](gpu-rough.md), [fields/marsh](gpu-fields-marsh.md),
[grass](gpu-grass-rendering.md), [buildings](gpu-modular-buildings.md) and
[terrain fire/smoke](gpu-terrain-fire-smoke.md). Their builders share the surface and
resource boundaries described here.


## Shared mud

`mud-ground` uses [Ground 050](https://ambientcg.com/a/Ground050), a procedural material by ambientCG, for MUD ground
hexes and BRIDGE_MUD on natural arches. Its two metres of puddled earth span 16 on the board, so its hollows read at
play distance. `mudSurface` (`board-fields.glsl`) decides the rest in world metres:

- **Water.** A slow field sinks parts of the ground. The hollows there fill, their waterline following the material's
  height, and carry the wetland pools' ripples and rain rings (`poolNormal`). Drained hollows are slick clay.
- **Moisture.** Earth darkens and shines towards the waterline and its clods slump; only the ridges dry. Mud on a bank
  is dull, without pools. Pools join over the smaller clods, shrink where the ground starts to tilt and stop short of a
  drop. The change from rough mud to a mirror passes through no shine at all (`sheenShare`): a half-closed film would
  throw the sun as a thin bright outline. Silt hides the bottom within a hand's depth and darkens further in
  (`siltyWater`).
- **Hue.** Mud is the local soil, soaked: it takes the colour of the ground it covers, so it is red on Mars, grey on
  volcanic ground and ochre in the desert.
- **Edge.** Lobes some metres wide break the hex's outline, and the ground just outside darkens before mud covers it.
- **Close up.** The stretched clods turn soft at the closest zooms. There the same maps lie over them once more, 4.3
  times finer, in tone and relief; the crumbs are gone once a pixel covers a decimetre, where they would only be grain.

Both surfaces sample the same maps at world coordinates, so muddy ground runs onto an arch without a break. The bridge
keeps its muddy walking surface, then fades deposits over the caprock and down the adjacent sides into the underlying
rock; the underside stays bare. Water uses the existing wet-surface BRDF: there is no second transparent surface, water
simulation or additional draw. Where mud loses the height competition, its surface-data reads are skipped, and boards
without mud read none of it. The frame cost of this version has not been measured. `biome-mud`, the earlier procedural
material, remains for park ponds and trench floors.
Marsh and quicksand retain their existing materials and vegetation.
