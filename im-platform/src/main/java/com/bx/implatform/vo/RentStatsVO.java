package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
@Schema(description = "租房业务统计")
public class RentStatsVO {

    private Long userCount;

    private Long landlordCount;

    private Long houseTotal;

    private Long houseOnline;

    private Long housePending;

    private Long applyPending;

    private Long reportPending;

    private Long appointmentTotal;

    private Long appointmentPending;

    private Long contractSigned;

    private Long contractPending;

    private Long reviewCount;

    private Double ratingAvg;

    @Schema(description = "近7天每日新增")
    private List<DailyItem> trend = new ArrayList<>();

    @Schema(description = "在架房源最多的城市")
    private List<CityItem> topCities = new ArrayList<>();

    @Data
    public static class DailyItem {

        @Schema(description = "日期 yyyy-MM-dd")
        private String date;

        private Long houses;

        private Long appointments;

        private Long contracts;
    }

    @Data
    public static class CityItem {

        private String city;

        private Long count;
    }
}
