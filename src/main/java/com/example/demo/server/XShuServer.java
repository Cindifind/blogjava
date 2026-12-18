package com.example.demo.server;

import jakarta.servlet.http.HttpServletRequest;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Service
public class XShuServer {
    @Autowired
    @Qualifier("redisTemplateDb2")
    private RedisTemplate<String, String> redisTemplate;
    @Value("${xingshu.auth.server.private-key:}")
    private String authServerPrivateKey;
    public ResponseEntity<Map<String, Object>> getSessionUrl(HttpServletRequest request) {
        if (authServerPrivateKey.isEmpty()) {
            return ResponseEntity.status(400).body(Map.of("error", "Auth server private key is not set"));
        }
        String header = request.getHeader("x-auth-token");
        String url = redisTemplate.opsForValue().get(header);
        if (url == null){
            url = getDefaultServer();
        }
        return ResponseEntity.ok(Map.of("url", url));
    }
    public ResponseEntity<Map<String, Object>> registerServer(Map<String, String> params) {
        String privateKey = params.get("privateKey");
        if (privateKey == null || !privateKey.equals(authServerPrivateKey)) {
            return ResponseEntity.status(400).body(Map.of("error", "Invalid private key"));
        }
        String weight = params.get("weight");
        try {
            int anInt = Integer.parseInt(weight);
            if (anInt <= 0){
                weight = "1";
            }
        } catch (NumberFormatException e) {
            return ResponseEntity.status(400).body(Map.of("error", "Invalid weight"));
        }
        String url = params.get("serverUrl");
        if (url == null) {
            return ResponseEntity.status(400).body(Map.of("error", "Invalid server URL"));
        }
        String info = redisTemplate.opsForValue().get("info");
        JSONObject infoJson = new JSONObject();
        if (info != null){
            infoJson = new JSONObject(info);
        }
        JSONObject registeredInfo = new JSONObject();
        Set<String> removeKeys = new HashSet<>();
        for (String key : infoJson.keySet()) {
            JSONObject item = infoJson.getJSONObject(key);
            long time = item.getLong("lastUpdated");
            long currentTimeMillis = System.currentTimeMillis();
            if (currentTimeMillis - time > 600000) {
                removeKeys.add(key); // Add key to removeKeys set
            }
        }
        for (String key : removeKeys) {
            infoJson.remove(key);
        }
        registeredInfo.put("weight", weight);
        registeredInfo.put("lastUpdated", System.currentTimeMillis());
        infoJson.put(url, registeredInfo);
        redisTemplate.opsForValue().set("info", infoJson.toString(), 3600);
        return ResponseEntity.ok(Map.of("message", "Server registered successfully"));
    }
    public String getDefaultServer() {
        String info = redisTemplate.opsForValue().get("info");
        if (info == null) {
            return null;
        }

        int total = 0;
        JSONObject infoJson = new JSONObject(info);
        Set<String> keySet = infoJson.keySet();
        for (String key : keySet) {
            JSONObject item = infoJson.getJSONObject(key);
            int weight = item.getInt("weight");
            total += weight;
        }
        int random = (int) (Math.random() * total);
        for (String key : keySet) {
            JSONObject item = infoJson.getJSONObject(key);
            int weight = item.getInt("weight");
            if (random < weight) {
                return key;
            }
            random -= weight;
        }
        return null;
    }
}
