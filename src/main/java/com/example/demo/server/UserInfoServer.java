package com.example.demo.server;

import com.example.demo.auth.mapper.UserInfoMapper;
import com.example.demo.auth.model.UserInfo;
import com.example.demo.auth.util.Argon2Util;
import com.example.demo.bilibliWebsocket.Json;
import kong.unirest.HttpResponse;
import kong.unirest.Unirest;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
public class UserInfoServer {
    @Autowired
    private RedisTemplate<String, String> redisTemplate;
    @Autowired
    private UserInfoMapper userInfoMapper;
    private static final Logger log = LoggerFactory.getLogger(UserInfoServer.class);
    // 用户信息缓存的键前缀，形如 user:info:{email}
    private static final String USER_INFO_KEY_PREFIX = "user:info:";
    // 用户信息缓存有效期，与accessToken保持一致
    private static final long USER_INFO_CACHE_SECONDS = TimeUnit.HOURS.toSeconds(1);
    // 登录一次性盐的键前缀，形如 login:salt:{email}
    private static final String ONE_TIME_SALT_KEY_PREFIX = "login:salt:";
    // 一次性盐的有效期（秒）
    private static final long ONE_TIME_SALT_SECONDS = 5;

    public Map<String, Object> login(String emailHash, String password, String salt) {
        // 通过 emailHash 从缓存中取出邮箱（与一次性盐同时写入，均为5秒有效）
        String email = emailHash == null ? null : redisTemplate.opsForValue().get(emailHash);
        // 取出并删除一次性盐，保证同一个盐只能使用一次
        String saltKey = email == null ? null : ONE_TIME_SALT_KEY_PREFIX + email;
        String cachedSalt = saltKey == null ? null : redisTemplate.opsForValue().get(saltKey);
        if (cachedSalt != null) {
            redisTemplate.delete(saltKey);
        }
        UserInfo userInfo = email == null ? null : userInfoMapper.getUserInfoByEmail(email);
        // 服务端用 邮箱 + 数据库中已哈希的密码 + 一次性盐 拼接后加静态盐做 Argon2 哈希，与客户端提交的哈希做恒时比较
        boolean passwordMatched = cachedSalt != null
                && password != null
                && cachedSalt.equals(salt)
                && userInfo != null
                && userInfo.getPassword() != null
                && equalsChar(Argon2Util.argon2Hash(emailHash + userInfo.getPassword() + cachedSalt, Argon2Util.SALT), password);
        log.info("emailHash: {}", emailHash);
        log.info("userInfo.getPassword {}", passwordMatched);
        log.info("cachedSalt: {}", cachedSalt);
        log.info("Argon2Util.SALT {}", Argon2Util.SALT);
        if (!passwordMatched) {
            Map<String, Object> response = new HashMap<>();
            response.put("code", 401);
            response.put("message", "用户不存在或账号密码不正确");
            return response;
        }

        // 检查Redis中是否已有可用的token
        // 使用特定的键格式: user:refresh_token:{email} 和 user:access_token:{email}
        String refreshTokenKey = "user:refresh_token:" + email;
        String accessTokenKey = "user:access_token:" + email;

        String existingRefreshToken = redisTemplate.opsForValue().get(refreshTokenKey);
        String existingAccessToken = redisTemplate.opsForValue().get(accessTokenKey);

        String refreshToken;
        String accessToken;

        if (existingRefreshToken != null && existingAccessToken != null) {
            // 情况1: 两个token都存在且有效，直接使用
            refreshToken = existingRefreshToken;
            accessToken = existingAccessToken;
        } else if (existingRefreshToken != null) {
            // 情况2: 只有refreshToken存在，使用refresh方法获取新的accessToken
            Map<String, Object> refreshResponse = refresh(existingRefreshToken);
            if ((int) refreshResponse.get("code") == 200) {
                refreshToken = (String) refreshResponse.get("refreshToken");
                accessToken = (String) refreshResponse.get("accessToken");
                // 更新Redis中的token
            } else {
                // refresh失败，重新生成两个token
                refreshToken = generateRefreshToken(48);
                accessToken = generateRefreshToken(36);
                storeTokensInRedis(email, refreshToken, accessToken);
            }
        } else {
            // 情况3: 都没有，重新生成两个token
            refreshToken = generateRefreshToken(48);
            accessToken = generateRefreshToken(36);
            storeTokensInRedis(email, refreshToken, accessToken);
        }

        Map<String, Object> response = new HashMap<>();
        userInfo.setPassword(null);
        response.put("code", 200);
        response.put("message", "登录成功");
        response.put("data", userInfo);
        try {
            HttpResponse<String> name = Unirest.get("https://users.qzone.qq.com/fcg-bin/cgi_get_portrait.fcg?uins=" + userInfo.getEmail().replaceAll("@qq.com", ""))
                    .header("Accept", "application/vnd.github.v3+json")
                    .asString();
            JSONObject QQname = new JSONObject(name.getBody().replaceAll(".*\\((.*)\\)", "$1"));
            JSONArray QQInfoArray = QQname.getJSONArray(userInfo.getEmail().replaceAll("@qq.com", ""));
            userInfo.setImgUrl(QQInfoArray.getString(0));
            userInfo.setName(QQInfoArray.getString(6));
        } catch (Exception e) {
            log.info("非qq邮箱登录");
        }

        userInfo.setAccessToken(accessToken);
        userInfo.setRefreshToken(refreshToken);
        // 登录成功后把用户信息写入缓存，供拦截器读取
        cacheUserInfo(userInfo);
        return response;
    }

    private void storeTokensInRedis(String email, String refreshToken, String accessToken) {
        // 使用特定的键格式存储token
        String refreshTokenKey = "user:refresh_token:" + email;
        String accessTokenKey = "user:access_token:" + email;

        // token到email的反向映射键
        String refreshTokenMappingKey = "token:refresh:" + refreshToken;
        String accessTokenMappingKey = "token:access:" + accessToken;

        // 获取旧的token，以便删除旧的映射
        String oldRefreshToken = redisTemplate.opsForValue().get(refreshTokenKey);
        String oldAccessToken = redisTemplate.opsForValue().get(accessTokenKey);

        // 使用 Lua 脚本原子性地设置所有键值对，并删除旧的映射
        String luaScript =
                """
                        -- 删除旧的token映射（如果存在）
                        if ARGV[9] ~= '' then
                            redis.call('DEL', 'token:refresh:' .. ARGV[9])
                        end
                        if ARGV[10] ~= '' then
                            redis.call('DEL', 'token:access:' .. ARGV[10])
                        end
                        
                        redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
                        redis.call('SET', KEYS[2], ARGV[3], 'EX', ARGV[4])
                        redis.call('SET', KEYS[3], ARGV[5], 'EX', ARGV[6])
                        redis.call('SET', KEYS[4], ARGV[7], 'EX', ARGV[8])
                        return 1""";
        DefaultRedisScript<Long> redisScript = new DefaultRedisScript<>(luaScript, Long.class);
        redisTemplate.execute(redisScript,
                Arrays.asList(refreshTokenKey, accessTokenKey, refreshTokenMappingKey, accessTokenMappingKey),
                refreshToken, String.valueOf(TimeUnit.DAYS.toSeconds(14)),
                accessToken, String.valueOf(TimeUnit.HOURS.toSeconds(1)),
                email, String.valueOf(TimeUnit.DAYS.toSeconds(14)),
                email, String.valueOf(TimeUnit.HOURS.toSeconds(1)),
                oldRefreshToken == null ? "" : oldRefreshToken,
                oldAccessToken == null ? "" : oldAccessToken);
    }

    public Map<String, Object> getSalt(String email, String hash) {
        Map<String, Object> response = new HashMap<>();
        response.put("code", 200);
        response.put("message", "获取盐成功");
        String isTrueEmail = Argon2Util.argon2Hash(email, Argon2Util.SALT);
        if (!isTrueEmail.equals(hash)) {
            response.put("data", Argon2Util.generateRandomSalt());
            return response;
        }
        // 动态生成一次性盐并写入缓存（5秒有效），同时缓存 emailHash 与邮箱的对应关系，均不再从数据库取盐
        String salt = Argon2Util.generateRandomSalt();
        redisTemplate.opsForValue().set(hash, email, ONE_TIME_SALT_SECONDS, TimeUnit.SECONDS);
        redisTemplate.opsForValue().set(ONE_TIME_SALT_KEY_PREFIX + email, salt, ONE_TIME_SALT_SECONDS, TimeUnit.SECONDS);
        response.put("data", salt);
        return response;
    }

    public Map<String, Object> refresh(String refreshToken) {
        Map<String, Object> response = new HashMap<>();

        String email = getEmailByRefreshToken(refreshToken);
        if (email == null) {
            response.put("code", 401);
            response.put("message", "刷新令牌无效");
            return response;
        }

        String refreshTokenKey = "user:refresh_token:" + email;
        String accessTokenKey = "user:access_token:" + email;
        String oldAccessToken = redisTemplate.opsForValue().get(accessTokenKey);

        String newRefreshToken = generateRefreshToken(48);
        String newAccessToken = generateRefreshToken(36);

        String luaScript =
                """
                local storedRefreshToken = redis.call('GET', KEYS[1])
                if not storedRefreshToken or storedRefreshToken ~= ARGV[5] then
                    return {0, '', ''}
                end
                local ttl = redis.call('TTL', KEYS[1])
                local DAY7 = 7 * 24 * 60 * 60
                local newRefreshToken = ARGV[1]
                local refreshTokenToReturn = ARGV[5]
                if ttl < DAY7 then
                    redis.call('SET', KEYS[1], newRefreshToken, 'EX', ARGV[2])
       
                    redis.call('DEL', 'token:refresh:' .. ARGV[5])
    
                    redis.call('SET', 'token:refresh:' .. newRefreshToken, ARGV[6], 'EX', ARGV[2])
                    refreshTokenToReturn = newRefreshToken
                end
                redis.call('SET', KEYS[2], ARGV[3], 'EX', ARGV[4])
                if ARGV[7] ~= '' then
                    redis.call('DEL', 'token:access:' .. ARGV[7])
                end
                redis.call('SET', 'token:access:' .. ARGV[3], ARGV[6], 'EX', ARGV[4])
                return {1, refreshTokenToReturn, ARGV[3]}
                """;

        DefaultRedisScript<List> redisScript = new DefaultRedisScript<>(luaScript, List.class);

        @SuppressWarnings("unchecked")
        List<Object> result = (List<Object>) redisTemplate.execute(
                redisScript,
                Arrays.asList(refreshTokenKey, accessTokenKey),
                newRefreshToken,
                String.valueOf(TimeUnit.DAYS.toSeconds(14)),
                newAccessToken,
                String.valueOf(TimeUnit.HOURS.toSeconds(1)),
                refreshToken,
                email,
                oldAccessToken == null ? "" : oldAccessToken
        );

        if (result == null || result.isEmpty() || ((Number) result.get(0)).intValue() == 0) {
            response.put("code", 401);
            response.put("message", "刷新令牌无效");
            return response;
        }

        response.put("code", 200);
        response.put("message", "刷新成功");
        response.put("refreshToken", result.get(1).toString());
        response.put("accessToken", result.get(2).toString());
        return response;
    }

    // 将用户信息写入缓存（不包含密码等敏感字段），供拦截器等读取
    public void cacheUserInfo(UserInfo userInfo) {
        if (userInfo == null || userInfo.getEmail() == null) {
            return;
        }
        UserInfo cacheUserInfo = new UserInfo();
        cacheUserInfo.setEmail(userInfo.getEmail());
        cacheUserInfo.setGrade(userInfo.getGrade());
        cacheUserInfo.setIsEnable(userInfo.isIsEnable());
        cacheUserInfo.setImgUrl(userInfo.getImgUrl());
        cacheUserInfo.setName(userInfo.getName());
        try {
            redisTemplate.opsForValue().set(USER_INFO_KEY_PREFIX + userInfo.getEmail(),
                    Json.JSON.writeValueAsString(cacheUserInfo),
                    USER_INFO_CACHE_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("写入用户信息缓存失败:{}", e.getMessage());
        }
    }

    // 优先从缓存中获取用户信息，未命中时回源数据库并重新写入缓存
    public UserInfo getUserInfoByEmail(String email) {
        if (email == null) {
            return null;
        }
        String cachedUserInfo = redisTemplate.opsForValue().get(USER_INFO_KEY_PREFIX + email);
        if (cachedUserInfo != null) {
            try {
                return Json.JSON.readValue(cachedUserInfo, UserInfo.class);
            } catch (Exception e) {
                log.error("解析用户信息缓存失败:{}", e.getMessage());
            }
        }
        UserInfo userInfo = userInfoMapper.getUserInfoByEmail(email);
        if (userInfo != null) {
            cacheUserInfo(userInfo);
        }
        return userInfo;
    }

    // 通过accessToken从缓存中获取用户信息
    public UserInfo getUserInfoByAccessToken(String accessToken) {
        return getUserInfoByEmail(getEmailByAccessToken(accessToken));
    }

    // 通过accessToken查询email
    public String getEmailByAccessToken(String accessToken) {
        String accessTokenMappingKey = "token:access:" + accessToken;
        return redisTemplate.opsForValue().get(accessTokenMappingKey);
    }

    // 通过refreshToken查询email
    public String getEmailByRefreshToken(String refreshToken) {
        String refreshTokenMappingKey = "token:refresh:" + refreshToken;
        return redisTemplate.opsForValue().get(refreshTokenMappingKey);
    }

    private String generateRefreshToken(int length) {
        byte[] token = new byte[length];
        new SecureRandom().nextBytes(token);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    private boolean equalsChar(String str1, String str2) {
        boolean result = true;
        char[] charArray1 = str1.toCharArray();
        char[] charArray2 = str2.toCharArray();
        if (charArray1.length != charArray2.length) {
            return false;
        }
        for (int i = 0; i < charArray1.length; i++) {
            if (charArray1[i] != charArray2[i]) {
                result = false;
            }
        }
        return result;
    }
}