package io.github.geoverselabs.mybatis.geometry.spatial;

import org.locationtech.jts.geom.Envelope;

/**
 * Longitude/latitude boxes that contain every point within a distance of a geometry, used as an
 * index-friendly prefilter for distance conditions in metres.
 *
 * <p>The box is computed on a sphere whose radius is the smallest radius of curvature of the WGS 84
 * ellipsoid (the meridian radius at the equator), so it is larger than needed for spherical
 * ({@value SpatialDialect#EARTH_MEAN_RADIUS} m) and ellipsoidal distances. For a centre at latitude
 * {@code φ} and angular distance {@code δ} the longitude half-width is {@code asin(sin δ / cos φ)},
 * evaluated at the latitude of the envelope farthest from the equator.</p>
 */
final class GeodeticBounds {

    /** Meridian radius of curvature of WGS 84 at the equator, {@code a (1 - e²)}: its smallest radius. */
    static final double MIN_RADIUS_OF_CURVATURE = 6_335_439.327;

    private GeodeticBounds() {
    }

    /**
     * Expand a longitude/latitude envelope by a distance.
     *
     * @param envelope the envelope in degrees
     * @param metres   the distance in metres (finite, not negative)
     * @return the expanded envelope, or null when the result would reach a pole or cross the
     *     antimeridian, or the envelope is not within longitude/latitude bounds; no prefilter is used then
     */
    static Envelope expand(Envelope envelope, double metres) {
        if (envelope == null || envelope.isNull() || !(metres >= 0) || Double.isInfinite(metres)) {
            return null;
        }
        if (envelope.getMinX() < -180 || envelope.getMaxX() > 180
            || envelope.getMinY() < -90 || envelope.getMaxY() > 90) {
            return null;
        }
        double delta = metres / MIN_RADIUS_OF_CURVATURE;
        if (delta >= Math.PI / 2) {
            return null;
        }
        double deltaDegrees = Math.toDegrees(delta);
        double minLat = envelope.getMinY() - deltaDegrees;
        double maxLat = envelope.getMaxY() + deltaDegrees;
        if (minLat <= -90 || maxLat >= 90) {
            return null;
        }
        double farthestLat = Math.toRadians(Math.max(Math.abs(envelope.getMinY()), Math.abs(envelope.getMaxY())));
        double ratio = Math.sin(delta) / Math.cos(farthestLat);
        if (ratio >= 1) {
            return null;
        }
        double deltaLon = Math.toDegrees(Math.asin(ratio));
        double minLon = envelope.getMinX() - deltaLon;
        double maxLon = envelope.getMaxX() + deltaLon;
        if (minLon < -180 || maxLon > 180) {
            return null;
        }
        return new Envelope(minLon, maxLon, minLat, maxLat);
    }
}
