package org.aurora.borealium.mesh;

/**
 * Tight per-section local-space AABB computed from surviving mesh vertices.
 * Coordinates are relative to the section origin (sectionX * 16, sectionY * 16, sectionZ * 16),
 * typically within [0.0, 16.0] (or Sodium's extended [-8.0, 24.0) model bounds).
 */
public record SectionBounds(
        float minX, float minY, float minZ,
        float maxX, float maxY, float maxZ
) {
    public float worldMinX(int sectionX) {
        return (sectionX << 4) + minX;
    }

    public float worldMinY(int sectionY) {
        return (sectionY << 4) + minY;
    }

    public float worldMinZ(int sectionZ) {
        return (sectionZ << 4) + minZ;
    }

    public float worldMaxX(int sectionX) {
        return (sectionX << 4) + maxX;
    }

    public float worldMaxY(int sectionY) {
        return (sectionY << 4) + maxY;
    }

    public float worldMaxZ(int sectionZ) {
        return (sectionZ << 4) + maxZ;
    }

    public float sizeX() {
        return maxX - minX;
    }

    public float sizeY() {
        return maxY - minY;
    }

    public float sizeZ() {
        return maxZ - minZ;
    }

    public float volume() {
        return Math.max(0.0f, sizeX()) * Math.max(0.0f, sizeY()) * Math.max(0.0f, sizeZ());
    }

    public boolean isValid() {
        return Float.isFinite(minX) && Float.isFinite(minY) && Float.isFinite(minZ)
                && Float.isFinite(maxX) && Float.isFinite(maxY) && Float.isFinite(maxZ)
                && minX <= maxX && minY <= maxY && minZ <= maxZ;
    }

    public SectionBounds union(SectionBounds other) {
        if (other == null) {
            return this;
        }
        return new SectionBounds(
                Math.min(this.minX, other.minX),
                Math.min(this.minY, other.minY),
                Math.min(this.minZ, other.minZ),
                Math.max(this.maxX, other.maxX),
                Math.max(this.maxY, other.maxY),
                Math.max(this.maxZ, other.maxZ)
        );
    }
}
