package io.github.geoverselabs.mybatis.geometry.spatial;

/**
 * Reference distance formulas, independent of the databases under test.
 */
final class Geodesy {

    static final double WGS84_A = 6378137.0;
    static final double WGS84_F = 1 / 298.257223563;
    static final double WGS84_B = WGS84_A * (1 - WGS84_F);

    private Geodesy() {
    }

    /** Great-circle distance in metres (haversine). */
    static double haversine(double lon1, double lat1, double lon2, double lat2, double radius) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
            + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * radius * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Distance on the WGS 84 ellipsoid in metres (Vincenty's inverse formula, sub-millimetre accuracy). */
    static double vincenty(double lon1, double lat1, double lon2, double lat2) {
        double l = Math.toRadians(lon2 - lon1);
        double u1 = Math.atan((1 - WGS84_F) * Math.tan(Math.toRadians(lat1)));
        double u2 = Math.atan((1 - WGS84_F) * Math.tan(Math.toRadians(lat2)));
        double sinU1 = Math.sin(u1);
        double cosU1 = Math.cos(u1);
        double sinU2 = Math.sin(u2);
        double cosU2 = Math.cos(u2);
        double lambda = l;
        double sinSigma;
        double cosSigma;
        double sigma;
        double cosSqAlpha;
        double cos2SigmaM;
        for (int i = 0; ; i++) {
            double sinLambda = Math.sin(lambda);
            double cosLambda = Math.cos(lambda);
            sinSigma = Math.sqrt(Math.pow(cosU2 * sinLambda, 2)
                + Math.pow(cosU1 * sinU2 - sinU1 * cosU2 * cosLambda, 2));
            if (sinSigma == 0) {
                return 0;
            }
            cosSigma = sinU1 * sinU2 + cosU1 * cosU2 * cosLambda;
            sigma = Math.atan2(sinSigma, cosSigma);
            double sinAlpha = cosU1 * cosU2 * sinLambda / sinSigma;
            cosSqAlpha = 1 - sinAlpha * sinAlpha;
            cos2SigmaM = cosSqAlpha == 0 ? 0 : cosSigma - 2 * sinU1 * sinU2 / cosSqAlpha;
            double c = WGS84_F / 16 * cosSqAlpha * (4 + WGS84_F * (4 - 3 * cosSqAlpha));
            double previous = lambda;
            lambda = l + (1 - c) * WGS84_F * sinAlpha
                * (sigma + c * sinSigma * (cos2SigmaM + c * cosSigma * (-1 + 2 * cos2SigmaM * cos2SigmaM)));
            if (Math.abs(lambda - previous) < 1e-13 || i > 200) {
                break;
            }
        }
        double uSq = cosSqAlpha * (WGS84_A * WGS84_A - WGS84_B * WGS84_B) / (WGS84_B * WGS84_B);
        double a = 1 + uSq / 16384 * (4096 + uSq * (-768 + uSq * (320 - 175 * uSq)));
        double b = uSq / 1024 * (256 + uSq * (-128 + uSq * (74 - 47 * uSq)));
        double deltaSigma = b * sinSigma * (cos2SigmaM + b / 4 * (cosSigma * (-1 + 2 * cos2SigmaM * cos2SigmaM)
            - b / 6 * cos2SigmaM * (-3 + 4 * sinSigma * sinSigma) * (-3 + 4 * cos2SigmaM * cos2SigmaM)));
        return WGS84_B * a * (sigma - deltaSigma);
    }

    /** Destination point on a sphere: {lon, lat} at {@code metres} from the start along {@code bearing} degrees. */
    static double[] destination(double lon, double lat, double bearing, double metres, double radius) {
        double d = metres / radius;
        double p1 = Math.toRadians(lat);
        double l1 = Math.toRadians(lon);
        double t = Math.toRadians(bearing);
        double p2 = Math.asin(Math.sin(p1) * Math.cos(d) + Math.cos(p1) * Math.sin(d) * Math.cos(t));
        double l2 = l1 + Math.atan2(Math.sin(t) * Math.sin(d) * Math.cos(p1), Math.cos(d) - Math.sin(p1) * Math.sin(p2));
        double lon2 = (Math.toDegrees(l2) + 540) % 360 - 180;
        return new double[]{lon2, Math.toDegrees(p2)};
    }
}
