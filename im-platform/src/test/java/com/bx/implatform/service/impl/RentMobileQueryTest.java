package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.bx.implatform.dto.HouseQueryDTO;
import com.bx.implatform.entity.Appointment;
import com.bx.implatform.entity.House;
import com.bx.implatform.entity.HouseFavorite;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.HouseFavoriteMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.vo.HouseVO;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RentMobileQueryTest {
    @Mock HouseFavoriteMapper favorites;
    @Mock UserMapper users;
    @Spy @InjectMocks HouseServiceImpl houses;
    @Spy @InjectMocks AppointmentServiceImpl visits;
    @Captor ArgumentCaptor<LambdaQueryWrapper<Appointment>> appointmentQuery;
    @Captor ArgumentCaptor<LambdaQueryWrapper<House>> houseQuery;
    @Captor ArgumentCaptor<LambdaQueryWrapper<HouseFavorite>> favoriteQuery;
    private MockedStatic<SessionContext> session;

    @BeforeAll
    static void metadata() {
        var config = new MybatisConfiguration();
        for (Class<?> type : List.of(Appointment.class, House.class, HouseFavorite.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(config, ""), type);
        }
    }

    @BeforeEach
    void login() {
        UserSession user = mock(UserSession.class);
        when(user.getUserId()).thenReturn(77L);
        session = mockStatic(SessionContext.class);
        session.when(SessionContext::getSession).thenReturn(user);
    }

    @AfterEach
    void logout() {
        session.close();
    }

    @Test
    void calendarScopesToLandlordAndUsesExclusiveEnd() {
        doReturn(new Page<Appointment>()).when(visits).page(any(), appointmentQuery.capture());
        visits.findAsLandlord(0, 1L, 10L, 100L, 200L, 91L);
        var query = appointmentQuery.getValue();
        String sql = query.getSqlSegment();
        assertTrue(sql.contains("landlord_id =") && sql.contains("appoint_time >=") && sql.contains("appoint_time < "));
        assertTrue(query.getParamNameValuePairs().values().containsAll(List.of(77L, 91L, 0, new Date(100), new Date(200))));
    }

    @Test
    void invalidRangeIsRejected() {
        assertThrows(GlobalException.class, () -> visits.findAsLandlord(null, 1L, 10L, 200L, 200L, null));
        assertThrows(GlobalException.class, () -> visits.findAsLandlord(null, 1L, 10L, null, 200L, null));
    }

    @Test
    void legacyListKeepsItsOrder() {
        doReturn(new Page<Appointment>()).when(visits).page(any(), appointmentQuery.capture());
        visits.findAsLandlord(null, 1L, 10L, null, null, null);
        assertTrue(appointmentQuery.getValue().getSqlSegment().contains("ORDER BY id DESC"));
    }

    @Test
    void statusZeroStillFiltersOwnedListings() {
        doReturn(new Page<House>()).when(houses).page(any(), houseQuery.capture());
        houses.findMine(1L, 10L, 0);
        var query = houseQuery.getValue();
        assertTrue(query.getSqlSegment().contains("status ="));
        assertTrue(query.getParamNameValuePairs().values().containsAll(List.of(77L, 0, false)));
    }

    @Test
    void chatSummaryHidesUnlistedHomesAndPreciseAddressesFromOtherUsers() {
        House house = new House();
        house.setDeleted(false);
        house.setLandlordId(88L);
        house.setAddress("5号楼");
        house.setStatus(3);
        doReturn(house).when(houses).getById(10L);
        assertNull(houses.chatSummary(10L));
        house.setStatus(1);
        assertNull(houses.chatSummary(10L).getAddress());
        house.setLandlordId(77L);
        assertEquals("5号楼", houses.chatSummary(10L).getAddress());
        house.setDeleted(true);
        assertNull(houses.chatSummary(10L));
    }

    @Test
    void favoritesAreLoadedInOneQueryForTheCurrentUser() {
        var page = new Page<House>();
        var first = new House();
        var second = new House();
        first.setId(11L);
        second.setId(12L);
        page.setRecords(List.of(first, second));
        doReturn(page).when(houses).page(any(), any());
        var fav = new HouseFavorite();
        fav.setHouseId(12L);
        when(favorites.selectList(any())).thenReturn(List.of(fav));
        HouseQueryDTO dto = new HouseQueryDTO();
        dto.setPageNo(1L);
        dto.setPageSize(10L);
        List<HouseVO> rows = houses.search(dto).getRecords();
        assertFalse(rows.get(0).getFavorited());
        assertTrue(rows.get(1).getFavorited());
        verify(favorites).selectList(favoriteQuery.capture());
        var query = favoriteQuery.getValue();
        assertTrue(query.getSqlSegment().contains("user_id ="));
        assertTrue(query.getParamNameValuePairs().values().containsAll(List.of(77L, 11L, 12L)));
    }
}
