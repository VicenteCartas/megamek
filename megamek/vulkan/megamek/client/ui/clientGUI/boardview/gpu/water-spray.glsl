// Copyright (C) 2026 The MegaMek Team. SPDX-License-Identifier: GPL-3.0-or-later
// Added only to the waterfall spray vertex shader. GpuWaterfall supplies the speed used to encode the particle vertices.

#ifdef waterSprayFlag
// WATER_DISCHARGE
const float SPRAY_GRAVITY = @STANDARD_GRAVITY@;
vec3 sprayCentre;
vec3 sprayUnits() { return vec3(u_metre, u_metre, u_levelHeight / @METRES_PER_LEVEL@); }
// Each vec4 holds two XY offsets. Only mist survives long enough for the wind to carry it.
vec2 sprayOffset(int tick) {
    vec4 pair = u_sprayPath[tick / 2];
    return (tick & 1) == 0 ? pair.xy : pair.zw;
}

// Project the trail onto the camera plane. Round puffs have no trail.
vec3 sprayQuad(vec3 p, vec3 trail, float size) {
    vec3 onScreen = trail - u_cameraDirection * dot(trail, u_cameraDirection);
    vec3 across = normalize(cross(u_cameraDirection, u_cameraUp));
    vec3 along = normalize(cross(across, u_cameraDirection));
    if (dot(onScreen, onScreen) > 1e-8) {
        along = normalize(onScreen);
        across = normalize(cross(u_cameraDirection, along));
    }
    // The sun as the flat picture sees it, so that its fragments can light it as a round billow.
    sunward = -normalize(u_light[2].xyz) * mat3(across, along, -u_cameraDirection);
    float stretch = size + length(onScreen);
    vec2 corner = v_diffuseUV * 2.0 - 1.0;
    return p + across * (corner.x * size) + along * (corner.y * stretch);
}
#endif

void waterSpray(inout vec4 pos) {
    #ifdef waterSprayFlag
    // Solve in metres and gravity-scaled seconds. The board can stretch its vertical axis.
    vec3 units = sprayUnits();
    float gravity = SPRAY_GRAVITY;
    float mist = step(0.75, a_color.a), droplet = step(0.25, a_color.a) - mist;
    float speed = a_color.b * @SPRAY_SPEED@;
    vec3 aim = normalize(a_normal);
    // Keep the schedule independent of the hit. Sample the packet once at launch, so a later
    // surge cannot redirect airborne droplets. Only real elapsed seconds drive the wind trail.
    // Mist hangs in the air for seconds, longest below a tall fall.
    float falls = smoothstep(.0, 1.3, landing.y);
    float period = mix(2.0 * speed * aim.z / gravity + .09, (2.5 + 1.6 * a_color.r) * (1.0 + .6 * falls), mist);
    float cycle = u_fallTime / period + a_color.r;
    float t = fract(cycle) * period;
    float launch = floor(cycle);
    float birth = (launch - a_color.r) * period;
    float volume = waterDischarge(landing.x, max(0.0, landing.y) - birth, a_color.g);
    // Mist outlasts the gaps between the surges of a fall.
    volume = mix(volume, max(volume, .35), mist * falls);
    vec2 jitter = fract(sin(vec2(launch * 12.9898 + a_color.r * 78.233,
          launch * 39.346 + a_color.g * 11.135)) * 43758.5453) - 0.5;
    vec3 flight = normalize(aim + vec3(jitter * 0.4, 0.0));
    speed *= .38 + .62 * volume;
    float life = mix(2.0 * speed * flight.z / gravity, period, mist);
    // A grade replaces the (non-negative) free-fall delay for spray from the slope.
    // Compute airtime relative to the water, then add its downhill velocity to the arc.
    float grade = max(0.0, -landing.y);
    flight.z -= grade * length(flight.xy);
    vec3 p = pos.xyz + vec3(jitter * .46 * u_metre, 0.0);
    p += units * flight * (speed * t) * (1.0 - mist);
    p.z -= 0.5 * units.z * gravity * t * t * (1.0 - mist);
    if (mist > 0.5) {
        float tick = min(t * 2.0 * sqrt(SPRAY_GRAVITY / max(.01, u_gravity)), 9.0);
        int first = min(int(tick), 8);
        vec2 carried = mix(sprayOffset(first), sprayOffset(first + 1), tick - float(first));
        p += units * vec3(flight.xy * ((.5 + .5 * speed) * t) + 2.0 * carried, speed * t);
    }
    float age = t / life;
    float alive = step(t, life) * smoothstep(.03, .55, volume);
    float seed = jitter.x + .5;
    float puff = mix(.72, 1.52, seed) * (.68 + 1.15 * age) * max(1.0, .13 * speed);
    float size = mix(mix(puff * mix(1.0, 1.6, falls), mix(.030, .070, seed), droplet),
          mix(.72, 1.34, seed) * (2.2 + 1.3 * speed) * (.6 + 1.1 * age), mist) * u_metre * alive * (.52 + .48 * volume);
    if (grade > 0.0) size *= mix(.32, .68, droplet);
    // A billow is as deep as it is wide. Its near side stands clear of the curtain and hides its foot.
    p -= u_cameraDirection * (.8 * size * mist);
    sprayCentre = p;
    vec3 velocity = units * (flight * speed - vec3(0.0, 0.0, gravity * t));
    // A burst below a fall is a jet at first and turns into a round cloud.
    pos.xyz = sprayQuad(p, velocity * (mix(.09 * falls * (1.0 - age) * (1.0 - mist), .022, droplet) * alive), size);
    // A tall fall breaks into far more mist than a jump at the foot of a rapid, which has no time in the air.
    // The wider a burst has spread, the thinner it is.
    float misty = mix(1.0 - .68 * smoothstep(1.0, 3.2, size / u_metre) * (1.0 - droplet), mix(.38, 1.0, falls), mist);
    // From straight above the whole depth of the mist lies in the view and would hide the pool.
    misty *= 1.0 - .5 * smoothstep(.7, .98, abs(normalize(u_cameraDirection).z)) * (1.0 - droplet);
    v_color = vec4(age, seed, alive * (.48 + .52 * volume) * misty, a_color.a);
    #endif
}
