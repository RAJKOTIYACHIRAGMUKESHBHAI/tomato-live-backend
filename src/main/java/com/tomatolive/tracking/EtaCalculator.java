package com.tomatolive.tracking;

import org.springframework.stereotype.Component;

@Component
public class EtaCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double AVG_CITY_SPEED_KMH = 22.0;

    public double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
            * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    public int estimateMinutes(
        String status,
        Double riderLat,
        Double riderLng,
        double restaurantLat,
        double restaurantLng,
        double deliveryLat,
        double deliveryLng
    ) {
        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
            return 0;
        }

        double restToDropKm = haversineKm(restaurantLat, restaurantLng, deliveryLat, deliveryLng);
        int restToDropMins = Math.max(2, (int) Math.ceil((restToDropKm / AVG_CITY_SPEED_KMH) * 60.0));

        if ("PICKED_UP".equals(status)) {
            if (riderLat != null && riderLng != null) {
                double riderToDropKm = haversineKm(riderLat, riderLng, deliveryLat, deliveryLng);
                return Math.max(1, (int) Math.ceil((riderToDropKm / AVG_CITY_SPEED_KMH) * 60.0));
            }
            return restToDropMins;
        }

        int prepBuffer = switch (status) {
            case "PLACED" -> 12;
            case "ACCEPTED" -> 8;
            case "READY" -> 2;
            default -> 5;
        };

        int riderToRestMins = 4;
        if (riderLat != null && riderLng != null) {
            double riderToRestKm = haversineKm(riderLat, riderLng, restaurantLat, restaurantLng);
            riderToRestMins = Math.max(1, (int) Math.ceil((riderToRestKm / AVG_CITY_SPEED_KMH) * 60.0));
        }

        return Math.max(1, Math.max(prepBuffer, riderToRestMins) + restToDropMins);
    }
}
