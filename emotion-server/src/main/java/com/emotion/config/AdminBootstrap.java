package com.emotion.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.emotion.entity.User;
import com.emotion.mapper.UserMapper;
import com.emotion.util.AuthContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

@Component
public class AdminBootstrap implements ApplicationRunner {
    private final UserMapper users;
    private final PasswordEncoder passwords;
    private final String username;
    private final String password;

    public AdminBootstrap(UserMapper users, PasswordEncoder passwords,
                          @Value("${bootstrap.admin.username:}") String username,
                          @Value("${bootstrap.admin.password:}") String password) {
        this.users = users;
        this.passwords = passwords;
        this.username = username;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (username.isEmpty() && password.isEmpty()) return;
        if (users.selectCount(new LambdaQueryWrapper<User>().eq(User::getRole, AuthContext.ROLE_SUPER_ADMIN)) > 0) return;
        if (username.trim().isEmpty() || username.length() > 50 || password.length() < 12
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("首次管理员需要有效用户名和至少 12 字符、最多 72 字节的密码");
        }
        User user = new User();
        user.setUsername(username.trim());
        user.setNickname(username.trim());
        user.setPassword(passwords.encode(password));
        user.setRole(AuthContext.ROLE_SUPER_ADMIN);
        user.setTokenVersion(0);
        user.setCreatedAt(LocalDateTime.now());
        users.insert(user);
    }
}
