// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
const float FUNGAL_DEBRIS = .3;

// Each family's cliff roles as data, from the role formulas of naturalMaterialFor.
// ramp: the ledge-cover smoothstep (low, high), its jitter, and how much a foot deposit raises it.
// trim: how much rim scour, thin cover (times a rock crest when z is 1) and an arid crest shoulder remove from the cover.
// kind: x the mantle (0 none, 1 meadow soil, 2 bank soil, 3 arid cap plates), y the foot deposit share, z 1 for a
// meadow's turf lip on earthen banks.
void cliffFamily(float familyId, out vec4 ramp, out vec4 trim, out vec3 kind) {
    // Rock.
    ramp = vec4(.4, .96, .55, 0.0); trim = vec4(0.0, .92, 0.0, 0.0); kind = vec3(0.0, 1.0, 0.0);
    if (isFamily(familyId, LUNAR_FAMILY)) {
        // Dust settles on everything that is not sheer. No wind strips it and few stones show through.
        ramp = vec4(.30, .66, .25, 0.0); trim = vec4(0.0, .3, 0.0, 0.0); kind = vec3(0.0, .3, 0.0);
    } else if (isFamily(familyId, 0.0) || isFamily(familyId, TROPICAL_FAMILY)) {
        trim = vec4(0.0); kind = vec3(1.0, 1.0, 1.0);
    } else if (isFamily(familyId, 1.0)) { // dirt
        ramp = vec4(.28, .9, .16, 0.0); trim = vec4(0.0, .9, 0.0, 0.0); kind = vec3(2.0, .6, 0.0);
    } else if (isFamily(familyId, 2.0)) { // sand
        ramp = vec4(.38, .94, .45, .15); trim = vec4(.92, 0.0, 0.0, 0.0); kind = vec3(0.0, .55, 0.0);
    } else if (isFamily(familyId, 5.0)) { // snow
        ramp = vec4(.36, .92, .5, .18); trim = vec4(.85, .88, 1.0, 0.0); kind = vec3(0.0);
    } else if (isFamily(familyId, DESERT_FAMILY) || isFamily(familyId, MARS_FAMILY)
          || isFamily(familyId, VOLCANO_FAMILY)) {
        ramp = vec4(.38, .96, .22, 0.0); trim = vec4(.9, .92, 0.0, .85); kind = vec3(3.0, .55, 0.0);
    } else if (isFamily(familyId, FUNGUS_FAMILY)) {
        ramp = vec4(.76, .97, 0.0, 0.0); trim = vec4(0.0, .9, 0.0, 0.0); kind = vec3(2.0, FUNGAL_DEBRIS, 0.0);
    }
}

// How far the stone fallen from a wall of this height reaches, in metres: over the whole mound against the wall
// (BoardRelief.talusHeight), and out on level ground (level 1) in fans with shorter stretches between. The taller drifts
// on the Moon are dust, with stones only at their foot.
float talusReach(float height, float variation, float level) {
    return min(.16 * height, 3.2) * mix(1.0, .4 + 1.2 * variation, level);
}

// How thick that stone lies, at a height above the wall's foot or a distance from it: close against the wall, thinning
// to single blocks. Below a bank of earth only patches of it lie.
float fallenStone(float above, float reach, float variation, float rock, float level) {
    float patches = exp(-max(above, 0.0) / (1.5 + 6.0 * variation)) * smoothstep(.28, .64, variation);
    float along = clamp(above / max(reach, .1), 0.0, 1.0);
    float start = mix(1.35, -.35, smoothstep(.40, .62, variation));
    float cone = smoothstep(start, start + .55, mix(above / max(reach, .1), 0.0, level)) * (1.0 - level * along);
    // Little of it stays lying on the ledges above the mound.
    cone *= 1.0 - .75 * smoothstep(1.2, 2.2, above / max(reach, .1));
    return mix(patches, .95 * cone, rock);
}

// The heaps fray out in clumps and single blocks.
float stoneClumps(vec2 p) {
    return .16 * biomeNoise(p / 2.1 + 5.3) + .18 * biomeNoise(p / .7 - 2.7) - .17;
}

// The scree ends in whole blocks: where it thins, the highest of them still stand out of the ground.
float screeShare(float amount, float height) {
    float soft = min(.05 + .5 * pixelMetres, .5);
    return smoothstep(.5 - soft, .5 + soft, amount + 6.8 * amount * (1.0 - amount) * (height - .42));
}

// Where a patch lies on a slope. Read from above alone it would run down the slope as a streak. The lean only cancels out
// on ground of some 20 degrees, gentler than any slope between two levels.
vec2 acrossSlope(vec3 p) { return p.xy + p.z * vec2(2.06, -1.59); }

// Sand and snow settle in the hollows of a rock first and lie as a film on the stone beside them (lies), so a wall comes
// out of a slope gradually and never ends on a line.
vec4 sandedStone(vec3 p, vec4 amount, vec4 height, out vec4 lies) {
    vec2 q = acrossSlope(p);
    float broken = .6 * biomeNoise(q / 3.7 + 3.1) + .4 * biomeNoise(q / 1.3 - 5.7);
    // No lone sliver of rock in the open sand or snow.
    amount = smoothstep(vec4(.30), vec4(.92), amount);
    vec4 stands = amount + amount * (1.0 - amount) * (smoothstep(.28, .72, broken) - .5 + 7.0 * (height - .5));
    float soft = min(.07 + .5 * pixelMetres, .5);
    lies = 1.0 - smoothstep(vec4(.5), vec4(1.15), stands);
    vec4 film = .85 * lies * (1.0 - smoothstep(vec4(.36), vec4(.58), height));
    return smoothstep(vec4(.5 - soft), vec4(.5 + soft), stands) * (1.0 - film);
}

// The themes whose loose sand drifts over their rock.
bool sandy(int id) {
    return id == 2 || id == int(DESERT_FAMILY) || id == int(MARS_FAMILY) || id == int(VOLCANO_FAMILY);
}

// The themes whose slopes of two levels open onto the rock of their cliffs. In the others a bank opens onto its soil.
bool stonySlope(int id) { return sandy(id) || id == 3 || id == 5 || id == int(LUNAR_FAMILY); }

// Blocks have the grey of the wall they broke from. Its photograph also shows leaves and weeds, giants at this scale.
vec3 screePigment(vec3 pigment) {
    return mix(pigment, dot(pigment, vec3(.2126, .7152, .0722)) * vec3(1.22, 1.055, .855), .85);
}

// Under snow and frost a rock is grey. Rusty stone would lie on the white like torn paper.
vec3 frostedRock(vec3 pigment) {
    return mix(pigment, dot(pigment, vec3(.2126, .7152, .0722)) * vec3(1.02, 1.0, .97), .7);
}

vec4 cliffCoating(float cover, float mantle, float deposit) {
    vec4 roles = vec4(cover, clamp(mantle, 0.0, 1.0 - cover), deposit, 0.0);
    roles.xy *= 1.0 - deposit;
    roles.w = max(0.0, 1.0 - roles.x - roles.y - roles.z);
    return roles;
}

// Wind strips the convex shoulder, leaving tongues of snow between exposed spurs.
// Evaluate the same field on both sides of the rim, including shallow earthen steps.
float snowScour(vec3 p, float below, vec3 fields, float pockets) {
    if (below >= 6.0) { return 0.0; }
    vec2 swept = TURN * (p.xy + p.z * vec2(.43, .27));
    float wind = biomeNoise(swept / vec2(5.7, 2.8) + .57 * fields.xy);
    float chips = GROUND_NOISE(swept / 19.0 + .317).r;
    float rock = .45 * wind + .28 * pockets + .17 * fields.x + .10 * chips;
    float reach = 1.4 + 4.6 * smoothstep(.34, .78, rock);
    return smoothstep(.432, .747, rock) * (1.0 - smoothstep(.1, reach, below));
}

// The face and the shelf below it share the same pattern of fallen stone.
// Soil banks retain their mantle. Weathered rock and lunar dust collect chips in pockets.
float bankScatter(float id, float rock, float pockets) {
    if (isFamily(id, 1.0)) { return rock; }
    // Turf grows over the small stones that fall. The blocks which stay in sight are modelled (BoardRelief).
    if (isFamily(id, 0.0) || isFamily(id, TROPICAL_FAMILY)) { return 0.0; }
    if (isFamily(id, 3.0) || isFamily(id, LUNAR_FAMILY)) {
        return mix(.86 * smoothstep(.34, .68, pockets), 1.0, rock);
    }
    return 1.0;
}

// How far a steep step opens its turf onto the earth beneath. A gentle step of one level keeps its turf whole: light and
// shade mark it. A higher one opens between hanging tufts, where little grows (growth 0 to 1).
float openedTurf(float levels, float growth) {
    return smoothstep(1.2, 2.6, levels + 1.6 * (growth - .5)) * mix(.45, .72, smoothstep(2.0, 4.0, levels));
}

// World distances are metres. The four weights select ground, mantle, foot debris and exposed wall.
// Resolve the landform independently of the renderer's texture packing and projection.
vec4 cliffRoles(float familyId, bool fungus, vec3 world, float up, float aboveFoot, float belowRim, float rock, vec3 fields,
      float sediment, float beach, bool sides, float floorMix, float altitude,
      out float variation, out float foot, out float rim, out float capPlates) {
    float broad = fields.x, fine = fields.y, region = fields.z;
    float pockets = textureLod(u_surfaceNoise, rainNoiseAt((world.xy + world.z * vec2(.43, .27)) / 92.0 + .57), 0.0).g;
    variation = broad * .4 + fine * .25 + pockets * .35;
    foot = exp(-max(aboveFoot, 0.0) / (1.5 + 6.0 * variation));
    // Stones slide off the steep face above their mound.
    float reach = talusReach(aboveFoot + belowRim, variation, 0.0);
    float deposit = fallenStone(aboveFoot, reach, variation + stoneClumps(world.xy), rock, 0.0) * mix(smoothstep(.1, .6, up), smoothstep(.48, .70, up), rock);
    // Banks (rock 0) keep their mantle; rock cliffs (rock 1) expose the wall; a contact breaks into patches.
    float exposure = clamp(rock + (variation - .5) * 1.2 * (4.0 * rock * (1.0 - rock)), 0.0, 1.0);
    // Exposed shoulders lose loose cover at the rim; sheltered patches keep it. A bank's mantle wears open.
    rim = 0.0;
    float scour = 0.0, shoulder = 0.0;
    IF_MEDIUM(belowRim < 7.0) {
        rim = 1.0 - smoothstep(.1, 1.0 + 2.0 * broad, belowRim);
        scour = (1.0 - smoothstep(.1, 3.0 + 4.0 * broad, belowRim)) * exposure
              * smoothstep(.30, .65, broad * .6 + pockets * .4);
        shoulder = (1.0 - smoothstep(.1, 1.3 + 1.6 * broad, belowRim)) * smoothstep(.28, .65, pockets)
              * smoothstep(.55, .94, up);
    }
    float coverUp = up;
    IF_MEDIUM(up < .985) {
        float bank = (1.0 - exposure) * (1.0 - smoothstep(.87, .985, up));
        coverUp -= .2 * bank * smoothstep(.32, .68, fine * .65 + pockets * .35);
    }
    float thin = smoothstep(.50, .72, region * .6 + broad * .3 + fine * .1) * smoothstep(.82, .97, up)
          * (1.0 - deposit) * (1.0 - .75 * foot);
    if (fungus) {
        // Weathering thins the crust on level ground.
        float aged = smoothstep(.45, .68, broad * .5 + region * .35 + fine * .15) * smoothstep(.88, .98, up)
              * (1.0 - sediment);
        // Mauve lowlands; cyan crust colonies above level zero and along raised rims.
        float levelMetres = u_levelHeight / u_metre;
        float rise = smoothstep(.25, .9, (aboveFoot + belowRim) / levelMetres);
        float raised = smoothstep(.15, 1.3, altitude / u_levelHeight);
        float lip = 1.0 - smoothstep(.1, 1.4 + 1.6 * pockets, belowRim);
        float growth = max(raised, lip * rise);
        float colonies = smoothstep(.28, .69, region * .5 + broad * .3 + pockets * .2);
        deposit = max(deposit * FUNGAL_DEBRIS, smoothstep(.48, .88, up) * mix(.10 * colonies, .28 + .70 * colonies, growth)
              * (1.0 - aged * .55));
        float cover = smoothstep(.76, .97, up) * (1.0 - .90 * thin * (1.0 - growth));
        float mantle = (1.0 - cover) * (1.0 - exposure) * (1.0 - smoothstep(.90, .99, up));
        capPlates = 0.0;
        return cliffCoating(cover, mantle, deposit);
    }
    vec4 ramp, trim;
    vec3 kind;
    cliffFamily(familyId, ramp, trim, kind);

    float cover = smoothstep(ramp.x, ramp.y, coverUp + (variation - .5) * ramp.z + deposit * ramp.w);
    cover *= 1.0 - max(trim.x * scour, max(trim.y * thin * mix(1.0, rim * exposure, trim.z), trim.w * shoulder * exposure));
    if (isFamily(familyId, 5.0) && sides) {
        // Snow curls over the sheltered parts of a bank.
        float lip = mix(.5, 2.2, fine * .4 + pockets * .6);
        cover = max(cover, (1.0 - smoothstep(lip * .4, lip, belowRim)) * (1.0 - exposure));
        cover *= 1.0 - snowScour(world, belowRim, fields, pockets);
    }
    if ((kind.x < .5 || kind.x > 2.5) && !isFamily(familyId, 4.0)) {
        // A slope is loose ground from its rim to its foot. Only a cliff shows its rock.
        cover = max(cover, 1.0 - exposure);
    }
    if (sandy(int(familyId + .5))) {
        // Drifts lean on the foot of the rock in tongues, over bank and wall alike.
        float tongue = .65 * biomeNoise(world.xy / 6.1 + vec2(17, -9)) + .35 * biomeNoise(world.xy / 2.3 + vec2(-5, 31));
        float high = mix(.3, min(.42 * (aboveFoot + belowRim), 5.0), smoothstep(.25, .8, tongue));
        cover = max(cover, 1.0 - smoothstep(.15 * high, high, aboveFoot));
    }
    if (kind.z > 0.0) {
        // Grasses can trail down a convex lip, with pockets of turf surviving on gentler banks.
        // A steep one, such as the bank above a shore, opens onto earth too, dense at the rim and sparse at the foot.
        IF_MEDIUM(sides && exposure < 1.0) {
            float fray = GROUND_NOISE((world.xy + world.z * vec2(.29, .41)) / 28.0 + .217).r;
            float growth = .50 * pockets + .24 * fine + .26 * fray;
            float depth = mix(.27, 1.95, smoothstep(.25, .75, growth));
            float lip = 1.0 - smoothstep(.06, depth, belowRim);
            float turf = smoothstep(.54, 1.03, up + .60 * (growth - .5));
            float levels = (aboveFoot + belowRim) * u_metre / u_levelHeight;
            float sward = mix(.08, .78, smoothstep(.1, .95, aboveFoot / max(aboveFoot + belowRim, .01)));
            turf = max(turf, mix(sward, 1.0, smoothstep(.28, .60, up))
                  * (1.0 - openedTurf(levels, growth)));
            // It climbs back from the level ground at the foot, so the bare earth does not end on the line of the step.
            turf = max(turf, 1.0 - smoothstep(.15, .5 + 2.2 * growth, aboveFoot));
            // Turf parts into clumps, down to single tufts at the edge, rather than fading over the earth.
            vec2 hang = acrossSlope(world);
            float clumps = .60 * biomeNoise(hang / 2.3 + 7.3) + .40 * biomeNoise(hang / .71 - 3.1);
            float grown = max(lip, turf);
            float soft = min(.13 + .6 * pixelMetres, .5);
            grown = smoothstep(.5 - soft, .5 + soft, grown + 5.0 * grown * (1.0 - grown) * (clumps - .5));
            cover = mix(grown, cover, exposure);
        }
        // The strip between a beach and a steep meadow bank exposes the bank's own soil below the turf.
        cover *= 1.0 - beach;
    }
    if (kind.z > 0.0 || isFamily(familyId, 3.0) || isFamily(familyId, 5.0)) {
        // A ledge halfway up a rock wall is too narrow for turf, gravel or a snow bank. Its foot and rim keep theirs.
        cover *= 1.0 - exposure * smoothstep(2.8, 5.2, aboveFoot) * smoothstep(.8, 2.4, belowRim)
              * (1.0 - smoothstep(.94, .99, up));
    }
    if (isFamily(familyId, 5.0)) {
        // Snow stays on the backs of the ledges in a slope and leaves their steep faces.
        cover = max(cover, .42 * smoothstep(.40, .85, up + .3 * (variation - .5)) * (1.0 - smoothstep(13.0, 19.0, aboveFoot + belowRim)));
    }
    float mantle = 0.0;
    if (kind.x > .5 && kind.x < 1.5) {
        mantle = (1.0 - cover) * (1.0 - exposure + rim * .5 * smoothstep(.25, .7, variation) * smoothstep(.15, .45, up));
    } else if (kind.x > 1.5 && kind.x < 2.5) {
        mantle = (1.0 - cover) * (1.0 - exposure) * (1.0 - smoothstep(.90, .99, up));
    } else if (kind.x > 2.5) {
        mantle = (1.0 - cover) * max(smoothstep(.82, .97, up), rim * smoothstep(.25, .90, up));
    }
    deposit *= kind.y * bankScatter(familyId, rock, pockets);
    capPlates = step(2.5, kind.x);
    vec4 roles = cliffCoating(cover, mantle, deposit);
    // Concrete carried onto another surface is loose aggregate, never a second paved slab.
    if (isFamily(familyId, 4.0)) roles = vec4(0.0, 0.0, 1.0, 0.0);
    return roles;
}

// Which deposits can accumulate on exposed stone, in sandstone and vegetated terrain respectively.
vec2 cliffDeposits(float id) {
    if (isFamily(id, 2.0) || isFamily(id, DESERT_FAMILY) || isFamily(id, MARS_FAMILY)) { return vec2(1.0, 0.0); }
    if (isFamily(id, 0.0) || isFamily(id, TROPICAL_FAMILY)) { return vec2(0.0, 1.0); }
    if (isFamily(id, 1.0) || isFamily(id, 3.0)) { return vec2(0.0, .65); }
    return vec2(0.0);
}

vec3 cliffFaults(vec3 p) {
    return GROUND_NOISE((p.xy + p.z * vec2(.61, -.47)) / 315.0).rgb - .5;
}

// Keep the horizontal offset between the two walls at the same bed height.
const vec2 CLIFF_Y_OFFSET = vec2(.37, 0.0);

// The geometric normal keeps the grain from stretching over tight folds and overhangs.
// A slope (exposure 0) carries the plateau's own ground over its rim: only the smooth normal may turn that, or its cracks
// would end along the edges of the triangles.
vec3 cliffPlanes(vec3 n, vec3 geometric, float exposure) {
    // The area retained by each projection is the matching component of the
    // facet normal. Drop grazing projections even where vertex normals turn
    // around a corner and would pull a horizontal layer down a vertical face.
    vec3 support = mix(vec3(1.0), smoothstep(vec3(.11), vec3(.39), abs(geometric)), smoothstep(0.0, .3, exposure));
    vec3 axis = max(abs(n) - .09, 0.0);
    // Keep bedding horizontal as the wall rounds over its shoulder.
    axis.z *= mix(smoothstep(.55, .84, abs(n.z)), smoothstep(.60, .86, min(abs(n.z), abs(geometric.z) + .08)), exposure);
    axis *= axis;
    axis *= axis * support;
    // At a fold all three preferred planes can be grazing. Fade to the physical face there.
    float sum = dot(axis, vec3(1.0));
    axis += max(0.0, .004 - sum) * geometric * geometric;
    return axis / max(sum, .004);
}

// Choose neighbouring patches once in world space. A bed wraps around a corner
// at the same height, without starting over at the next hex or vertical repeat.
void cliffOffsets(vec3 p, vec3 mass, out vec2 first, out vec2 second, out float blend) {
    float field = .47 + .35 * mass.b + dot(p, vec3(.0047, -.0061, .012));
    translatedTop(mass.rg * vec2(.16, .07), field, first, second, blend);
    if (blend > .94) { first = second; blend = 0.0; }
    if (blend < .06) { blend = 0.0; }
}

// Colour and wear follow the beds responsible for the ledges. Use world height for
// seams and runoff so they wrap corners and survive a change of projection.
void weatherCliff(vec3 p, float up, float aboveFoot, float belowRim, float hardness, float exposed,
      vec2 deposits, vec3 mass, float reliefHeight, float cavity, inout vec3 pigment, inout float roughness) {
    float grain = reliefHeight - .5;
    vec2 q = p.xy + vec2(-.57, .83) * p.z;
    vec3 chips = GROUND_NOISE(q / 24.0).rgb - .5;
    chips *= 1.0 - smoothstep(.12, .51, pixelMetres);
    float pocket = clamp(.45 - 1.1 * grain + .6 * (1.0 - cavity) + .25 * chips.r, 0.0, 1.0);
    float pale = 1.0 - smoothstep(.2, 3.6 + 4.0 * mass.r, belowRim);
    float toe = 1.0 - smoothstep(.0, clamp((aboveFoot + belowRim) * .35, .1, 7.0), aboveFoot);
    vec3 color = pigment;
    float rough = roughness;
    float relief = .98 + .56 * (hardness - .5) + 1.04 * mass.r + .24 * chips.g + .17 * pale;
    color *= max(.34, relief + .34 * grain) * (1.0 - .22 * toe * pocket);
    float sand = deposits.x, soil = deposits.y;
    color *= 1.0 + (1.0 - .65 * (1.0 - sand)) * vec3(.36, -.02, -.39) * (mass.g + .14 * chips.b);
    if (sand > 0.0) {
        // Iron-rich laminae in the softer sandstone, with pale, abraded upper edges.
        float z = p.z + .056 * p.x - .039 * p.y + .46 * mass.g + .09 * chips.r + .11 * grain;
        vec2 uv = vec2((p.x + .73 * p.y) / 170.0, z / 21.0);
        vec3 band = GROUND_NOISE(uv).rgb - .5;
        float iron = (.41 - band.g) * smoothstep(-.12, .31, band.r + .42 * pocket - .17 * hardness);
        float visible = 1.0 - smoothstep(.09, .52, pixelMetres);
        color *= 1.0 + sand * visible * (vec3(.38, .50, .60) * band.b - vec3(.22, .53, .62) * iron);
        rough += sand * .1 * band.g * visible;
    }
    if (soil > 0.0) {
        vec3 seep = GROUND_NOISE(p.xy / 45.0 + p.z * vec2(.0013, -.0017) + .015 * chips.rg).rgb - .5;
        float stain = smoothstep(.08, .46, seep.r + .35 * mass.b + .36 * pocket - .1);
        stain *= 1.0 - smoothstep(.2, .84, up);
        stain *= 1.0 - smoothstep(.24, .82, pixelMetres);
        color *= 1.0 + soil * (vec3(.09) - stain * vec3(.46, .405, .34));
        rough -= .18 * soil * stain;
        // Broken lichen in blotches, biased to recesses and the foot. The slope of the coarse facets must not outline it.
        float blotch = .6 * biomeNoise(q / 1.7 + 4.1) + .4 * biomeNoise(q / .47 - 2.3) - .5;
        float damp = .54 * mass.b + .44 * chips.b + .27 * pocket + .32 * toe + .15 * stain + .8 * blotch;
        float life = smoothstep(.34, .62, damp);
        life *= soil * (1.0 - smoothstep(.2, .75, pixelMetres));
        vec3 crust = mix(vec3(.18, .19, .084), vec3(.063, .086, .024), clamp(toe + stain, 0.0, 1.0));
        crust *= .45 + 2.0 * dot(color, vec3(.2126, .7152, .0722)) + .52 * chips.g;
        color = mix(color, crust, life * .72);
        rough = mix(rough, .96, life);
    }
    pigment = mix(pigment, color, exposed);
    roughness = mix(roughness, clamp(rough, .3, 1.0), exposed);
}
