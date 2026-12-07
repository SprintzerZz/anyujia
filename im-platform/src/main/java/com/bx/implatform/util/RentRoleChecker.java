package com.bx.implatform.util;

import com.bx.implatform.entity.User;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Roles are read from the database on every check so that granting or revoking them takes effect without re-login.
 */
@Component
@RequiredArgsConstructor
public class RentRoleChecker {

    private final UserMapper userMapper;

    public User requireAdmin(Long userId) {
        User user = loadUser(userId);
        if (!Boolean.TRUE.equals(user.getIsAdmin())) {
            throw new GlobalException("您没有管理员权限");
        }
        return user;
    }

    public User requireLandlord(Long userId) {
        User user = loadUser(userId);
        if (!Boolean.TRUE.equals(user.getIsLandlord())) {
            throw new GlobalException("请先完成房东认证");
        }
        return user;
    }

    public boolean isAdmin(Long userId) {
        User user = userMapper.selectById(userId);
        return !Objects.isNull(user) && Boolean.TRUE.equals(user.getIsAdmin());
    }

    private User loadUser(Long userId) {
        User user = userMapper.selectById(userId);
        if (Objects.isNull(user)) {
            throw new GlobalException("用户不存在");
        }
        return user;
    }
}
