package com.latticemc.lattice.world;

import net.minecraft.core.Vec3i;
import net.minecraft.world.phys.AABB;

/** Retains one immutable pickup region without changing query ownership. */
public final class PickupQueryBounds {
    private AABB source;
    private AABB inflated;
    private int reachX;
    private int reachY;
    private int reachZ;

    public AABB get(final AABB bounds, final Vec3i reach) {
        final int x = reach.getX();
        final int y = reach.getY();
        final int z = reach.getZ();
        if (this.source != null && this.reachX == x && this.reachY == y && this.reachZ == z
            && (this.source == bounds || sameBounds(this.source, bounds))) {
            this.source = bounds;
            return this.inflated;
        }
        this.source = bounds;
        this.reachX = x;
        this.reachY = y;
        this.reachZ = z;
        this.inflated = bounds.inflate(x, y, z);
        return this.inflated;
    }

    private static boolean sameBounds(final AABB left, final AABB right) {
        return sameBits(left.minX, right.minX) && sameBits(left.minY, right.minY)
            && sameBits(left.minZ, right.minZ) && sameBits(left.maxX, right.maxX)
            && sameBits(left.maxY, right.maxY) && sameBits(left.maxZ, right.maxZ);
    }

    private static boolean sameBits(final double left, final double right) {
        return Double.doubleToRawLongBits(left) == Double.doubleToRawLongBits(right);
    }
}
