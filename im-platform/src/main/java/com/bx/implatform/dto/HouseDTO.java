package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

import java.math.BigDecimal;
import java.util.List;

@Data
@Schema(description = "发布/编辑房源DTO")
public class HouseDTO {

    @Schema(description = "房源id,编辑时必填")
    private Long id;

    @NotBlank(message = "标题不能为空")
    @Length(max = 64, message = "标题不能超过64个字符")
    @Schema(description = "标题")
    private String title;

    @NotBlank(message = "省份不能为空")
    @Length(max = 32, message = "省份不能超过32个字符")
    @Schema(description = "省份")
    private String province;

    @NotBlank(message = "城市不能为空")
    @Length(max = 32, message = "城市不能超过32个字符")
    @Schema(description = "城市")
    private String city;

    @NotBlank(message = "区县不能为空")
    @Length(max = 32, message = "区县不能超过32个字符")
    @Schema(description = "区县")
    private String district;

    @NotBlank(message = "小区不能为空")
    @Length(max = 64, message = "小区不能超过64个字符")
    @Schema(description = "小区")
    private String community;

    @Length(max = 255, message = "详细地址不能超过255个字符")
    @Schema(description = "详细地址")
    private String address;

    @NotNull(message = "请在地图上选择房源位置")
    @DecimalMin(value = "-180", message = "经度不正确")
    @DecimalMax(value = "180", message = "经度不正确")
    @Schema(description = "经度(GCJ-02)")
    private BigDecimal longitude;

    @NotNull(message = "请在地图上选择房源位置")
    @DecimalMin(value = "-90", message = "纬度不正确")
    @DecimalMax(value = "90", message = "纬度不正确")
    @Schema(description = "纬度(GCJ-02)")
    private BigDecimal latitude;

    @NotNull(message = "出租方式不能为空")
    @Schema(description = "出租方式 1:整租 2:合租")
    private Integer rentType;

    @NotNull(message = "室不能为空")
    @Min(value = 0, message = "室不能小于0")
    @Max(value = 20, message = "室不能大于20")
    @Schema(description = "室")
    private Integer rooms;

    @NotNull(message = "厅不能为空")
    @Min(value = 0, message = "厅不能小于0")
    @Max(value = 20, message = "厅不能大于20")
    @Schema(description = "厅")
    private Integer halls;

    @NotNull(message = "卫不能为空")
    @Min(value = 0, message = "卫不能小于0")
    @Max(value = 20, message = "卫不能大于20")
    @Schema(description = "卫")
    private Integer baths;

    @NotNull(message = "面积不能为空")
    @DecimalMin(value = "1", message = "面积不能小于1平方米")
    @Schema(description = "面积(平方米)")
    private BigDecimal area;

    @Length(max = 32, message = "楼层不能超过32个字符")
    @Schema(description = "楼层描述")
    private String floor;

    @Length(max = 16, message = "朝向不能超过16个字符")
    @Schema(description = "朝向")
    private String orientation;

    @NotNull(message = "租金不能为空")
    @Min(value = 1, message = "租金必须大于0")
    @Max(value = 1000000, message = "租金过大")
    @Schema(description = "月租金(元)")
    private Integer price;

    @Length(max = 32, message = "付款方式不能超过32个字符")
    @Schema(description = "付款方式")
    private String payType;

    @Length(max = 255, message = "配套设施不能超过255个字符")
    @Schema(description = "配套设施,逗号分隔")
    private String facilities;

    @Length(max = 2048, message = "描述不能超过2048个字符")
    @Schema(description = "房源描述")
    private String description;

    @Valid
    @NotEmpty(message = "请至少上传一张房源图片")
    @Size(max = 9, message = "最多上传9张图片")
    @Schema(description = "房源图片,第一张为封面")
    private List<HouseImageDTO> images;
}
