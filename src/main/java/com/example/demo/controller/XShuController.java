package com.example.demo.controller;

import com.example.demo.server.XShuServer;
import jakarta.servlet.http.HttpServletRequest;
import org.example.text.client.Client;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class XShuController {
    @Autowired
    private XShuServer xShuServer;
    @GetMapping("/session")
    @Client(address = "/api/session", name = "session")
    public ResponseEntity<Map<String, Object>> getSession(HttpServletRequest request) {
        return xShuServer.getSessionUrl(request);
    }
    @GetMapping("/register")
    @Client(address = "/api/register", name = "register")
    public ResponseEntity<Map<String, Object>> registerServer(Map<String, String> params) {
        return xShuServer.registerServer(params);
    }
}
