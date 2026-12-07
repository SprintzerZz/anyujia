package com.bx.implatform.util;

/**
 * 经纬度距离计算。坐标统一使用 GCJ-02(国内地图组件返回的坐标系),短距离内误差可忽略
 */
public final class GeoUtil {

    private static final double EARTH_RADIUS_M = 6371008.8;

    /**
     * 每纬度约111公里
     */
    public static final double KM_PER_DEGREE = 111.0;

    private GeoUtil() {
    }

    public static double distanceMeters(double lng1, double lat1, double lng2, double lat2) {
        double radLat1 = Math.toRadians(lat1);
        double radLat2 = Math.toRadians(lat2);
        double dLat = radLat2 - radLat1;
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(radLat1) * Math.cos(radLat2) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /**
     * 给定半径对应的经度跨度,高纬度地区经度线收窄
     */
    public static double lngDegrees(double radiusKm, double lat) {
        return radiusKm / (KM_PER_DEGREE * Math.max(Math.cos(Math.toRadians(lat)), 0.01));
    }
}
