package com.example.demo.controller;

import com.example.demo.server.UserInfoServer;
import org.example.text.client.Client;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController

public class LoginController {
    private static final Logger log = LoggerFactory.getLogger(LoginController.class);
    @Autowired
    private UserInfoServer userInfoServer;

    @Client(address = "/login", name = "login")
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestParam String emailHash, @RequestParam String password, @RequestParam String salt) {
        return ResponseEntity.ok(userInfoServer.login(emailHash, password, salt));
    }

    @Client(address = "/getsalt", name = "getsalt")
    @GetMapping("/getsalt")
    public ResponseEntity<Map<String, Object>> getSalt(@RequestParam String email, @RequestParam String hash) {
        return ResponseEntity.ok(userInfoServer.getSalt(email, hash));
    }
    @Client(address = "/refresh", name = "refresh")
    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refresh(@RequestBody String refreshToken) {
        JSONObject jsonObject = new JSONObject(refreshToken);
        return ResponseEntity.ok(userInfoServer.refresh(jsonObject.getString("refreshToken")));
    }

}
