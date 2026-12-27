package com.bx.implatform.service.impl;

import com.bx.implatform.service.BlacklistService;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.dto.HouseDTO;
import com.bx.implatform.dto.HouseImageDTO;
import com.bx.implatform.dto.HouseMapQueryDTO;
import com.bx.implatform.dto.HouseQueryDTO;
import com.bx.implatform.dto.ReviewDTO;
import com.bx.implatform.entity.House;
import com.bx.implatform.entity.HouseConsult;
import com.bx.implatform.entity.HouseFavorite;
import com.bx.implatform.entity.HouseImage;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.HouseStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.enums.RentType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.HouseConsultMapper;
import com.bx.implatform.mapper.HouseFavoriteMapper;
import com.bx.implatform.mapper.HouseImageMapper;
import com.bx.implatform.mapper.HouseMapper;
import com.bx.implatform.mapper.HouseReviewMapper;
import com.bx.implatform.mapper.HouseViewHistoryMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.HouseService;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.util.GeoUtil;
import com.bx.implatform.util.RentMessageSender;
import com.bx.implatform.util.RentRoleChecker;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.HouseCardVO;
import com.bx.implatform.vo.HouseContactVO;
import com.bx.implatform.vo.HouseImageVO;
import com.bx.implatform.vo.HouseMapVO;
import com.bx.implatform.vo.RatingStatVO;
import com.bx.implatform.vo.HouseVO;
import com.bx.implatform.vo.PageVO;
import com.bx.implatform.vo.PrivateMessageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HouseServiceImpl extends ServiceImpl<HouseMapper, House> implements HouseService {

    /**
     * 同一租客对同一房源在该时间内重复联系,不再重复发送房源卡片
     */
    private static final long CARD_RESEND_INTERVAL_MS = 10 * 60 * 1000L;

    /**
     * 地图可视区域最大跨度(度),约200公里,避免缩到全国时一次扫描过多数据
     */
    private static final double MAP_MAX_SPAN_DEGREES = 2.0;

    private static final int MAP_MAX_MARKERS = 200;

    private final HouseImageMapper houseImageMapper;
    private final HouseConsultMapper houseConsultMapper;
    private final UserMapper userMapper;
    private final HouseFavoriteMapper houseFavoriteMapper;
    private final HouseViewHistoryMapper houseViewHistoryMapper;
    private final HouseReviewMapper houseReviewMapper;
    private final FriendService friendService;
    private final BlacklistService blacklistService;
    private final NotificationService notificationService;
    private final SensitiveFilterUtil sensitiveFilterUtil;
    private final RentRoleChecker roleChecker;
    private final RentMessageSender rentMessageSender;

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Long publish(HouseDTO dto) {
        UserSession session = SessionContext.getSession();
        roleChecker.requireLandlord(session.getUserId());
        validHouse(dto);
        House house = new House();
        fillHouse(house, dto);
        house.setLandlordId(session.getUserId());
        house.setStatus(HouseStatus.PENDING.code());
        house.setRejectReason("");
        house.setViewCount(0);
        house.setDeleted(false);
        house.setCreatedTime(new Date());
        house.setUpdatedTime(new Date());
        this.save(house);
        saveImages(house.getId(), dto.getImages());
        log.info("发布房源,房东id:{},房源id:{}", session.getUserId(), house.getId());
        return house.getId();
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public void modify(HouseDTO dto) {
        UserSession session = SessionContext.getSession();
        if (Objects.isNull(dto.getId())) {
            throw new GlobalException("房源id不能为空");
        }
        roleChecker.requireLandlord(session.getUserId());
        validHouse(dto);
        House house = getOwnHouse(dto.getId(), session.getUserId());
        fillHouse(house, dto);
        house.setStatus(HouseStatus.PENDING.code());
        house.setRejectReason("");
        house.setUpdatedTime(new Date());
        this.updateById(house);
        LambdaQueryWrapper<HouseImage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseImage::getHouseId, house.getId());
        houseImageMapper.delete(wrapper);
        saveImages(house.getId(), dto.getImages());
        log.info("编辑房源,房东id:{},房源id:{}", session.getUserId(), house.getId());
    }

    @Override
    public void offline(Long id) {
        UserSession session = SessionContext.getSession();
        House house = getOwnHouse(id, session.getUserId());
        if (!HouseStatus.ONLINE.code().equals(house.getStatus())) {
            throw new GlobalException("只有已上架的房源才能下架");
        }
        updateStatus(id, HouseStatus.ONLINE, HouseStatus.OFFLINE);
    }

    @Override
    public void online(Long id) {
        UserSession session = SessionContext.getSession();
        House house = getOwnHouse(id, session.getUserId());
        if (!HouseStatus.OFFLINE.code().equals(house.getStatus())) {
            throw new GlobalException("只有已下架的房源才能重新上架");
        }
        // 下架状态只能由审核通过的上架状态转入,内容未变化,无需重新审核
        updateStatus(id, HouseStatus.OFFLINE, HouseStatus.ONLINE);
    }

    @Override
    public void delete(Long id) {
        UserSession session = SessionContext.getSession();
        getOwnHouse(id, session.getUserId());
        LambdaUpdateWrapper<House> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(House::getId, id);
        wrapper.set(House::getDeleted, true);
        wrapper.set(House::getUpdatedTime, new Date());
        this.update(wrapper);
        log.info("删除房源,房东id:{},房源id:{}", session.getUserId(), id);
    }

    @Override
    public PageVO<HouseVO> findMine(Long pageNo, Long pageSize, Integer status) {
        UserSession session = SessionContext.getSession();
        LambdaQueryWrapper<House> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(House::getLandlordId, session.getUserId());
        wrapper.eq(status != null, House::getStatus, status);
        wrapper.eq(House::getDeleted, false);
        wrapper.orderByDesc(House::getUpdatedTime, House::getId);
        return toPageVO(this.page(new Page<>(pageNo, pageSize), wrapper));
    }

    @Override
    public PageVO<HouseVO> search(HouseQueryDTO dto) {
        LambdaQueryWrapper<House> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(House::getStatus, HouseStatus.ONLINE.code());
        wrapper.eq(House::getDeleted, false);
        wrapper.eq(StrUtil.isNotBlank(dto.getProvince()), House::getProvince, StrUtil.trim(dto.getProvince()));
        wrapper.eq(StrUtil.isNotBlank(dto.getCity()), House::getCity, StrUtil.trim(dto.getCity()));
        wrapper.eq(StrUtil.isNotBlank(dto.getDistrict()), House::getDistrict, StrUtil.trim(dto.getDistrict()));
        applyFilters(wrapper, dto.getRentType(), dto.getMinPrice(), dto.getMaxPrice(), dto.getRooms());
        if (StrUtil.isNotBlank(dto.getKeyword())) {
            String keyword = dto.getKeyword().trim();
            wrapper.and(wp -> wp.like(House::getTitle, keyword).or().like(House::getCommunity, keyword));
        }
        Integer sort = Objects.isNull(dto.getSort()) ? 0 : dto.getSort();
        boolean byDistance = sort == 3;
        if (byDistance) {
            if (Objects.isNull(dto.getLongitude()) || Objects.isNull(dto.getLatitude())) {
                throw new GlobalException("请先获取当前位置");
            }
            double lng = dto.getLongitude();
            double lat = dto.getLatitude();
            double radiusKm = Objects.isNull(dto.getRadiusKm()) ? 10 : dto.getRadiusKm();
            double dLat = radiusKm / GeoUtil.KM_PER_DEGREE;
            double dLng = GeoUtil.lngDegrees(radiusKm, lat);
            // 先用外接矩形走 idx_lat_lng 索引,再按球面距离精确过滤
            wrapper.between(House::getLatitude, lat - dLat, lat + dLat);
            wrapper.between(House::getLongitude, lng - dLng, lng + dLng);
            String distanceSql = String.format(Locale.ROOT,
                "ST_Distance_Sphere(point(longitude, latitude), point(%.6f, %.6f))", lng, lat);
            wrapper.apply(distanceSql + " <= {0}", radiusKm * 1000);
            wrapper.last("order by " + distanceSql + ", id desc");
        } else if (sort == 1) {
            wrapper.orderByAsc(House::getPrice);
            wrapper.orderByDesc(House::getId);
        } else if (sort == 2) {
            wrapper.orderByDesc(House::getPrice);
            wrapper.orderByDesc(House::getId);
        } else {
            wrapper.orderByDesc(House::getId);
        }
        PageVO<HouseVO> page = toPageVO(this.page(new Page<>(dto.getPageNo(), dto.getPageSize()), wrapper));
        if (!page.getRecords().isEmpty()) {
            List<Long> ids = page.getRecords().stream().map(HouseVO::getId).toList();
            Set<Long> favorites = houseFavoriteMapper.selectList(Wrappers.<HouseFavorite>lambdaQuery()
                .select(HouseFavorite::getHouseId)
                .eq(HouseFavorite::getUserId, SessionContext.getSession().getUserId())
                .in(HouseFavorite::getHouseId, ids)).stream()
                .map(HouseFavorite::getHouseId).collect(Collectors.toSet());
            page.getRecords().forEach(vo -> vo.setFavorited(favorites.contains(vo.getId())));
        }
        if (byDistance) {
            page.getRecords().forEach(vo -> {
                if (!Objects.isNull(vo.getLongitude()) && !Objects.isNull(vo.getLatitude())) {
                    vo.setDistance((int)Math.round(GeoUtil.distanceMeters(dto.getLongitude(), dto.getLatitude(),
                        vo.getLongitude().doubleValue(), vo.getLatitude().doubleValue())));
                }
            });
        }
        return page;
    }

    @Override
    public List<HouseMapVO> findForMap(HouseMapQueryDTO dto) {
        if (dto.getMinLng() > dto.getMaxLng() || dto.getMinLat() > dto.getMaxLat()) {
            throw new GlobalException("地图范围不正确");
        }
        if (dto.getMaxLng() - dto.getMinLng() > MAP_MAX_SPAN_DEGREES
            || dto.getMaxLat() - dto.getMinLat() > MAP_MAX_SPAN_DEGREES) {
            throw new GlobalException("地图范围过大,请放大地图后查看");
        }
        LambdaQueryWrapper<House> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(House::getStatus, HouseStatus.ONLINE.code());
        wrapper.eq(House::getDeleted, false);
        wrapper.between(House::getLatitude, dto.getMinLat(), dto.getMaxLat());
        wrapper.between(House::getLongitude, dto.getMinLng(), dto.getMaxLng());
        applyFilters(wrapper, dto.getRentType(), dto.getMinPrice(), dto.getMaxPrice(), dto.getRooms());
        wrapper.orderByDesc(House::getId);
        wrapper.last("limit " + MAP_MAX_MARKERS);
        return this.list(wrapper).stream().map(house -> {
            HouseMapVO vo = new HouseMapVO();
            vo.setId(house.getId());
            vo.setTitle(house.getTitle());
            vo.setCoverImage(house.getCoverImage());
            vo.setCommunity(house.getCommunity());
            vo.setLayout(layoutText(house));
            vo.setArea(house.getArea());
            vo.setRentType(house.getRentType());
            vo.setPrice(house.getPrice());
            vo.setLongitude(house.getLongitude());
            vo.setLatitude(house.getLatitude());
            return vo;
        }).collect(Collectors.toList());
    }

    private void applyFilters(LambdaQueryWrapper<House> wrapper, Integer rentType, Integer minPrice, Integer maxPrice,
        Integer rooms) {
        wrapper.eq(!Objects.isNull(rentType), House::getRentType, rentType);
        wrapper.ge(!Objects.isNull(minPrice), House::getPrice, minPrice);
        wrapper.le(!Objects.isNull(maxPrice), House::getPrice, maxPrice);
        if (!Objects.isNull(rooms)) {
            if (rooms >= 4) {
                wrapper.ge(House::getRooms, 4);
            } else {
                wrapper.eq(House::getRooms, rooms);
            }
        }
    }

    private String layoutText(House house) {
        return String.format("%d室%d厅%d卫", house.getRooms(), house.getHalls(), house.getBaths());
    }
    @Override
    public HouseVO chatSummary(Long id) {
        House house = getById(id);
        if (house == null || house.getDeleted()) {
            return null;
        }
        boolean owner = house.getLandlordId().equals(SessionContext.getSession().getUserId());
        if (!owner && !HouseStatus.ONLINE.code().equals(house.getStatus())) {
            return null;
        }
        HouseVO summary = new HouseVO();
        summary.setId(id);
        summary.setLandlordId(house.getLandlordId());
        summary.setStatus(house.getStatus());
        summary.setTitle(house.getTitle());
        summary.setCommunity(house.getCommunity());
        summary.setCoverImage(house.getCoverImage());
        summary.setPrice(house.getPrice());
        if (owner) {
            summary.setCity(house.getCity());
            summary.setDistrict(house.getDistrict());
            summary.setAddress(house.getAddress());
        }
        return summary;
    }

    @Override
    public HouseVO findById(Long id) {
        UserSession session = SessionContext.getSession();
        House house = this.getById(id);
        if (Objects.isNull(house) || house.getDeleted()) {
            throw new GlobalException("房源不存在");
        }
        boolean isOwner = house.getLandlordId().equals(session.getUserId());
        if (!HouseStatus.ONLINE.code().equals(house.getStatus()) && !isOwner
            && !roleChecker.isAdmin(session.getUserId())) {
            throw new GlobalException("房源已下架或正在审核中");
        }
        if (!isOwner && HouseStatus.ONLINE.code().equals(house.getStatus())) {
            // 显式保留updated_time,避免浏览计数触发 on update current_timestamp
            LambdaUpdateWrapper<House> wrapper = Wrappers.lambdaUpdate();
            wrapper.eq(House::getId, id);
            wrapper.setSql("view_count = view_count + 1, updated_time = updated_time");
            this.update(wrapper);
            house.setViewCount(house.getViewCount() + 1);
        }
        if (!isOwner) {
            houseViewHistoryMapper.upsert(session.getUserId(), id);
        }
        HouseVO vo = buildVOs(List.of(house)).get(0);
        LambdaQueryWrapper<HouseFavorite> favoriteWrapper = Wrappers.lambdaQuery();
        favoriteWrapper.eq(HouseFavorite::getUserId, session.getUserId());
        favoriteWrapper.eq(HouseFavorite::getHouseId, id);
        vo.setFavorited(houseFavoriteMapper.exists(favoriteWrapper));
        RatingStatVO houseStat = houseReviewMapper.statByHouse(id);
        vo.setRatingAvg(houseStat.getAvg());
        vo.setReviewCount(houseStat.getCount());
        RatingStatVO landlordStat = houseReviewMapper.statByLandlord(house.getLandlordId());
        vo.setLandlordRatingAvg(landlordStat.getAvg());
        vo.setLandlordReviewCount(landlordStat.getCount());
        LambdaQueryWrapper<HouseImage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseImage::getHouseId, id);
        wrapper.orderByAsc(HouseImage::getSort);
        List<HouseImage> images = houseImageMapper.selectList(wrapper);
        vo.setImages(images.stream().map(i -> BeanUtils.copyProperties(i, HouseImageVO.class)).collect(Collectors.toList()));
        return vo;
    }

    @Override
    public PageVO<HouseVO> findPending(Long pageNo, Long pageSize) {
        roleChecker.requireAdmin(SessionContext.getSession().getUserId());
        LambdaQueryWrapper<House> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(House::getStatus, HouseStatus.PENDING.code());
        wrapper.eq(House::getDeleted, false);
        wrapper.orderByAsc(House::getUpdatedTime);
        return toPageVO(this.page(new Page<>(pageNo, pageSize), wrapper));
    }

    @Override
    public void review(ReviewDTO dto) {
        UserSession session = SessionContext.getSession();
        roleChecker.requireAdmin(session.getUserId());
        if (!dto.getApproved() && StrUtil.isBlank(dto.getReason())) {
            throw new GlobalException("请填写驳回原因");
        }
        House house = this.getById(dto.getId());
        if (Objects.isNull(house)) {
            throw new GlobalException("房源不存在");
        }
        LambdaUpdateWrapper<House> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(House::getId, dto.getId());
        wrapper.eq(House::getStatus, HouseStatus.PENDING.code());
        wrapper.eq(House::getDeleted, false);
        wrapper.set(House::getStatus, dto.getApproved() ? HouseStatus.ONLINE.code() : HouseStatus.REJECTED.code());
        wrapper.set(House::getRejectReason, dto.getApproved() ? "" : dto.getReason());
        if (!this.update(wrapper)) {
            throw new GlobalException("房源不存在或已被审核");
        }
        String content = dto.getApproved() ? String.format("您的房源「%s」已审核通过并上架", house.getTitle()) :
            String.format("您的房源「%s」未通过审核,原因:%s", house.getTitle(), dto.getReason());
        notificationService.notify(house.getLandlordId(), NotificationType.HOUSE_REVIEW,
            dto.getApproved() ? "房源审核通过" : "房源审核未通过", content, house.getId());
        log.info("审核房源,房源id:{},审核人:{},结果:{}", dto.getId(), session.getUserId(), dto.getApproved());
    }

    @Override
    public HouseContactVO contact(Long id) {
        UserSession session = SessionContext.getSession();
        Long tenantId = session.getUserId();
        House house = this.getById(id);
        if (Objects.isNull(house) || house.getDeleted() || !HouseStatus.ONLINE.code().equals(house.getStatus())) {
            throw new GlobalException("房源不存在或已下架");
        }
        Long landlordId = house.getLandlordId();
        if (landlordId.equals(tenantId)) {
            throw new GlobalException("这是您自己发布的房源");
        }
        blacklistService.checkInteraction(tenantId, landlordId, "房东暂不接受您的咨询");
        if (!friendService.isFriend(tenantId, landlordId) || !friendService.isFriend(landlordId, tenantId)) {
            friendService.addFriend(tenantId, landlordId);
        }
        boolean sendCard = recordConsult(house, tenantId);
        HouseContactVO vo = new HouseContactVO();
        vo.setLandlord(friendService.findFriend(landlordId));
        if (sendCard) {
            vo.setCardMessage(sendHouseCard(house, session));
        }
        log.info("联系房东,租客id:{},房东id:{},房源id:{},发送卡片:{}", tenantId, landlordId, id, sendCard);
        return vo;
    }

    /**
     * 记录咨询
     *
     * @return 是否需要发送房源卡片
     */
    private boolean recordConsult(House house, Long tenantId) {
        Date now = new Date();
        HouseConsult consult = findConsult(house.getId(), tenantId);
        if (Objects.isNull(consult)) {
            consult = new HouseConsult();
            consult.setHouseId(house.getId());
            consult.setTenantId(tenantId);
            consult.setLandlordId(house.getLandlordId());
            consult.setCreatedTime(now);
            consult.setLastConsultTime(now);
            try {
                houseConsultMapper.insert(consult);
                return true;
            } catch (DuplicateKeyException e) {
                // 并发请求已插入记录,按重复咨询处理
                consult = findConsult(house.getId(), tenantId);
            }
        }
        boolean expired = now.getTime() - consult.getLastConsultTime().getTime() > CARD_RESEND_INTERVAL_MS;
        if (expired) {
            LambdaUpdateWrapper<HouseConsult> wrapper = Wrappers.lambdaUpdate();
            wrapper.eq(HouseConsult::getId, consult.getId());
            wrapper.set(HouseConsult::getLastConsultTime, now);
            houseConsultMapper.update(null, wrapper);
        }
        return expired;
    }

    private HouseConsult findConsult(Long houseId, Long tenantId) {
        LambdaQueryWrapper<HouseConsult> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseConsult::getHouseId, houseId);
        wrapper.eq(HouseConsult::getTenantId, tenantId);
        return houseConsultMapper.selectOne(wrapper);
    }

    private PrivateMessageVO sendHouseCard(House house, UserSession session) {
        HouseCardVO card = new HouseCardVO();
        card.setHouseId(house.getId());
        card.setTitle(house.getTitle());
        card.setCoverImage(house.getCoverImage());
        card.setPrice(house.getPrice());
        card.setRentType(house.getRentType());
        card.setLayout(layoutText(house));
        card.setArea(house.getArea());
        card.setDistrict(house.getDistrict());
        card.setCommunity(house.getCommunity());
        // 当前终端由前端用返回值插入,其他终端走推送
        return rentMessageSender.send(session.getUserId(), session.getTerminal(), house.getLandlordId(),
            MessageType.HOUSE_CARD, card);
    }

    private void validHouse(HouseDTO dto) {
        if (!RentType.isValid(dto.getRentType())) {
            throw new GlobalException("出租方式不正确");
        }
    }

    private void fillHouse(House house, HouseDTO dto) {
        house.setTitle(filterText(dto.getTitle()));
        house.setProvince(dto.getProvince().trim());
        house.setCity(dto.getCity().trim());
        house.setDistrict(dto.getDistrict().trim());
        house.setCommunity(filterText(dto.getCommunity()));
        house.setAddress(filterText(dto.getAddress()));
        house.setLongitude(dto.getLongitude());
        house.setLatitude(dto.getLatitude());
        house.setRentType(dto.getRentType());
        house.setRooms(dto.getRooms());
        house.setHalls(dto.getHalls());
        house.setBaths(dto.getBaths());
        house.setArea(dto.getArea());
        house.setFloor(StrUtil.nullToEmpty(dto.getFloor()));
        house.setOrientation(StrUtil.nullToEmpty(dto.getOrientation()));
        house.setPrice(dto.getPrice());
        house.setPayType(StrUtil.nullToEmpty(dto.getPayType()));
        house.setFacilities(StrUtil.nullToEmpty(dto.getFacilities()));
        house.setDescription(filterText(dto.getDescription()));
        house.setCoverImage(dto.getImages().get(0).getThumbUrl());
    }

    private String filterText(String text) {
        if (StrUtil.isBlank(text)) {
            return "";
        }
        return sensitiveFilterUtil.filter(text.trim());
    }

    private void saveImages(Long houseId, List<HouseImageDTO> images) {
        for (int i = 0; i < images.size(); i++) {
            HouseImage image = new HouseImage();
            image.setHouseId(houseId);
            image.setUrl(images.get(i).getUrl());
            image.setThumbUrl(images.get(i).getThumbUrl());
            image.setSort(i);
            houseImageMapper.insert(image);
        }
    }

    private House getOwnHouse(Long id, Long userId) {
        House house = this.getById(id);
        if (Objects.isNull(house) || house.getDeleted()) {
            throw new GlobalException("房源不存在");
        }
        if (!house.getLandlordId().equals(userId)) {
            throw new GlobalException("只能操作自己发布的房源");
        }
        return house;
    }

    private void updateStatus(Long id, HouseStatus from, HouseStatus to) {
        LambdaUpdateWrapper<House> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(House::getId, id);
        wrapper.eq(House::getStatus, from.code());
        wrapper.set(House::getStatus, to.code());
        wrapper.set(House::getUpdatedTime, new Date());
        if (!this.update(wrapper)) {
            throw new GlobalException("房源状态已变化,请刷新后重试");
        }
    }

    private PageVO<HouseVO> toPageVO(Page<House> page) {
        return new PageVO<>(page.getTotal(), buildVOs(page.getRecords()));
    }

    @Override
    public List<HouseVO> buildVOs(List<House> houses) {
        if (houses.isEmpty()) {
            return new ArrayList<>();
        }
        Set<Long> landlordIds = houses.stream().map(House::getLandlordId).collect(Collectors.toSet());
        Map<Long, User> userMap = userMapper.selectBatchIds(landlordIds).stream()
            .collect(Collectors.toMap(User::getId, Function.identity()));
        return houses.stream().map(house -> {
            HouseVO vo = BeanUtils.copyProperties(house, HouseVO.class);
            User landlord = userMap.get(house.getLandlordId());
            if (!Objects.isNull(landlord)) {
                vo.setLandlordNickName(landlord.getNickName());
                vo.setLandlordHeadImage(landlord.getHeadImageThumb());
            }
            return vo;
        }).collect(Collectors.toList());
    }
}
