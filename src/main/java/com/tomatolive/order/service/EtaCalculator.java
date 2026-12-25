package com.tomatolive.order.service;

import com.tomatolive.rider.service.RiderStateService;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class EtaCalculator {

    public static final double EARTH_RADIUS_METERS = 6_371_000.0;
    public static final double DEFAULT_AVERAGE_SPEED_KMH = 25.0;

    private final double averageSpeedMetersPerSecond;

    @Autowired
    public EtaCalculator() {
        this(DEFAULT_AVERAGE_SPEED_KMH);
    }

    public EtaCalculator(double averageSpeedKmh) {
        if (!Double.isFinite(averageSpeedKmh) || averageSpeedKmh <= 0.0) {
            throw new IllegalArgumentException("Average speed must be a finite positive value in km/h.");
        }
        this.averageSpeedMetersPerSecond = averageSpeedKmh * 1000.0 / 3600.0;
    }

    public EtaEstimate calculate(
            String orderStatus,
            UUID riderId,
            Double riderLat,
            Double riderLng,
            Instant locationUpdatedAt,
            Double restaurantLat,
            Double restaurantLng,
            Double deliveryLat,
            Double deliveryLng,
            Instant now) {
        if (orderStatus == null || isTerminalStatus(orderStatus) || riderId == null) {
            return EtaEstimate.unavailable();
        }
        if (!RiderStateService.isOnline(locationUpdatedAt, now)) {
            return EtaEstimate.unavailable();
        }
        if (!isValidCoordinate(riderLat, riderLng)
                || !isValidCoordinate(restaurantLat, restaurantLng)
                || !isValidCoordinate(deliveryLat, deliveryLng)) {
            return EtaEstimate.unavailable();
        }
        double distanceMeters = haversineMeters(riderLat, riderLng, deliveryLat, deliveryLng);
        double rawMinutes = distanceMeters / averageSpeedMetersPerSecond / 60.0;
        if (!Double.isFinite(rawMinutes) || rawMinutes < 0.0 || rawMinutes > Integer.MAX_VALUE) {
            return EtaEstimate.unavailable();
        }
        int roundedMinutes = (int) Math.ceil(rawMinutes);
        return new EtaEstimate(true, roundedMinutes);
    }

    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double sinLat = Math.sin(dLat / 2.0);
        double sinLng = Math.sin(dLng / 2.0);
        double a = sinLat * sinLat + Math.cos(rLat1) * Math.cos(rLat2) * sinLng * sinLng;
        double clamped = Math.min(1.0, Math.max(0.0, a));
        return EARTH_RADIUS_METERS * 2.0 * Math.asin(Math.sqrt(clamped));
    }

    private static boolean isTerminalStatus(String status) {
        return "DELIVERED".equals(status) || "CANCELLED".equals(status);
    }

    private static boolean isValidCoordinate(Double lat, Double lng) {
        if (lat == null || lng == null || !Double.isFinite(lat) || !Double.isFinite(lng)) {
            return false;
        }
        return lat >= -90.0 && lat <= 90.0 && lng >= -180.0 && lng <= 180.0;
    }

    public record EtaEstimate(boolean available, Integer etaMinutes) {

        public static EtaEstimate unavailable() {
            return new EtaEstimate(false, null);
        }
    }
}
