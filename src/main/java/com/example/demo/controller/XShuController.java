package com.example.demo.controller;

import com.example.demo.server.XShuServer;
import jakarta.servlet.http.HttpServletRequest;
import org.example.text.client.Client;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/xingshu")
public class XShuController {
    @Autowired
    private XShuServer xShuServer;
    @GetMapping("/session")
    @Client(address = "/api/xingshu/session", name = "xingshuSession")
    public ResponseEntity<Map<String, Object>> getSession(HttpServletRequest request) {
        return xShuServer.getSessionUrl(request);
    }
    @PostMapping("/register")
    @Client(address = "/api/xingshu/register", name = "xingshuRegister")
    public ResponseEntity<Map<String, Object>> registerServer(@RequestBody Map<String, String> params) {
        return xShuServer.registerServer(params);
    }
}
