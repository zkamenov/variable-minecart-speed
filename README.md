# VariableMinecartSpeed

Paper plugin for Server1. All minecart variants (rideable, chest/storage,
hopper, powered/furnace, TNT, spawner, and command minecarts) start with a max
speed of 8 m/s. Crossing the block supporting the rail changes that max speed
as follows:

- Copper block (unoxidized, exposed, weathered, or oxidized; waxed or unwaxed): multiply by 0.80
- Gold block: multiply by 1.25
- Iron block: reset to 8 m/s

The max speed is capped at 100 m/s. Paper's minecart API uses a 0.4 default
max-speed value, so the plugin converts meters per second by dividing by 20.
Server1's world must have the built-in `minecart_improvements` feature pack
enabled for that per-cart cap to control high-speed travel. Without it, the
legacy movement path limits occupied carts to 1.5 blocks per tick (30 m/s),
even when Paper reports a higher per-cart cap. The feature pack is now enabled
in Server1's world data.

The plugin leaves normal velocity changes to Minecraft, so powered rails use
their original acceleration and carts are not automatically driven to their
max speed. Uphill travel preserves the speed already reached so elevation does
not add a separate plugin slowdown. At the default 8 m/s cap, carts on dry
track carry legacy powered rail momentum into unpowered powered rails on
straight and sloped sections. Paper handles the braking and movement.
If high-speed movement drifts off a curve, the plugin projects the cart back
onto the curved rail and preserves its speed
while aligning its direction. The current speed and last track-support block
are saved in the minecart's persistent data so chunk unloads and server
restarts preserve the adjusted speed without applying the same block twice.
Rail recovery only snaps a cart forward onto a nearby rail connected to the
rail it just left, with a clear collision-free path. This prevents recovery
from pulling a cart through a solid block or switching it to a separate
parallel track, while still allowing carts to leave an open track end.

Use `/cartinfo` while riding or standing within 8 blocks of a minecart to see
its configured cap, Paper max-speed value, velocity vector, measured travel
speed averaged over the latest 20 server ticks, passenger state, and support
block. The velocity vector is shown separately because it can differ from the
distance the cart actually travels along the track in a tick.

Enabling `minecart_improvements` changes minecart movement throughout the
world, including rail and redstone timing on existing contraptions.

Build and install to the local Server1 plugin directory with:

```sh
./build.sh
```
