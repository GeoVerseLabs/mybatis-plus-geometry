package io.github.geoverselabs.mybatis.geometry.spatial;

import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Envelope;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class GeodeticBoundsTest {

    @Test
    void boxContainsEveryPointWithinTheDistanceOnTheSphereAndTheEllipsoid() {
        Random random = new Random(20261214);
        int checked = 0;
        for (int c = 0; c < 400; c++) {
            double lon = -170 + random.nextDouble() * 340;
            double lat = -80 + random.nextDouble() * 160;
            double metres = Math.pow(10, 1 + random.nextDouble() * 4.7); // 10 m .. 500 km
            Envelope box = GeodeticBounds.expand(new Envelope(lon, lon, lat, lat), metres);
            if (box == null) {
                continue;
            }
            // points on the circle are the hardest case for the box
            for (int i = 0; i < 64; i++) {
                double bearing = i * 360.0 / 64;
                double[] onSphere = Geodesy.destination(lon, lat, bearing, metres, SpatialDialect.EARTH_MEAN_RADIUS);
                assertThat(box.contains(onSphere[0], onSphere[1]))
                    .as("sphere %s,%s %s m bearing %s", lon, lat, metres, bearing).isTrue();
            }
            // random points near the box border, kept when within the ellipsoidal distance
            for (int i = 0; i < 200; i++) {
                double x = box.getMinX() - 0.1 * box.getWidth() + random.nextDouble() * 1.2 * box.getWidth();
                double y = box.getMinY() - 0.1 * box.getHeight() + random.nextDouble() * 1.2 * box.getHeight();
                if (Geodesy.vincenty(lon, lat, x, y) <= metres
                    || Geodesy.haversine(lon, lat, x, y, SpatialDialect.EARTH_MEAN_RADIUS) <= metres) {
                    assertThat(box.contains(x, y)).as("%s,%s within %s m of %s,%s", x, y, metres, lon, lat).isTrue();
                    checked++;
                }
            }
        }
        assertThat(checked).isGreaterThan(10_000);
    }

    @Test
    void boxIsReasonablyTight() {
        Envelope box = GeodeticBounds.expand(new Envelope(121.47, 121.47, 31.23, 31.23), 10_000);
        double latHalf = 10_000 / 111_195.0;
        assertThat(box.getHeight() / 2).isBetween(latHalf, latHalf * 1.01);
        double lonHalf = latHalf / Math.cos(Math.toRadians(31.23));
        assertThat(box.getWidth() / 2).isBetween(lonHalf, lonHalf * 1.02);
    }

    @Test
    void envelopesAreExpandedOnEverySide() {
        Envelope box = GeodeticBounds.expand(new Envelope(121, 122, 31, 32), 1_000);
        assertThat(box.getMinX()).isLessThan(121);
        assertThat(box.getMaxX()).isGreaterThan(122);
        assertThat(box.getMinY()).isLessThan(31);
        assertThat(box.getMaxY()).isGreaterThan(32);
        assertThat((Object) GeodeticBounds.expand(new Envelope(121, 122, 31, 32), 0))
            .isEqualTo(new Envelope(121, 122, 31, 32));
    }

    @Test
    void noBoxNearPolesAcrossTheAntimeridianOrOutsideLongitudeLatitude() {
        assertThat((Object) GeodeticBounds.expand(new Envelope(0, 0, 89.95, 89.95), 10_000)).isNull();
        assertThat((Object) GeodeticBounds.expand(new Envelope(0, 0, -89.95, -89.95), 10_000)).isNull();
        assertThat((Object) GeodeticBounds.expand(new Envelope(179.95, 179.95, 0, 0), 10_000)).isNull();
        assertThat((Object) GeodeticBounds.expand(new Envelope(13_000_000, 13_000_000, 3_000_000, 3_000_000), 10)).isNull();
        assertThat((Object) GeodeticBounds.expand(new Envelope(0, 0, 0, 0), 20_000_000)).isNull();
        assertThat((Object) GeodeticBounds.expand(new Envelope(0, 0, 0, 0), -1)).isNull();
        assertThat((Object) GeodeticBounds.expand(new Envelope(), 1)).isNull();
        assertThat((Object) GeodeticBounds.expand(new Envelope(0, 0, 65, 65), 3_000_000)).isNull();
    }
}
