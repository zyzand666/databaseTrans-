package com.company.migrator.config;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Forward React BrowserRouter SPA paths to /index.html while keeping /api, /sse and static assets untouched.
 * Uses PathPatternParser-safe segment patterns (Spring Boot 2.7 compatible).
 */
@Controller
public class SpaForwardController {

    @GetMapping(value = {
            "/{p1:^(?!(?:api|sse|mcp|assets|error)$)[^\\.]*$}",
            "/{p1:^(?!(?:api|sse|mcp|assets|error)$)[^\\.]*$}/{p2:[^\\.]*}",
            "/{p1:^(?!(?:api|sse|mcp|assets|error)$)[^\\.]*$}/{p2:[^\\.]*}/{p3:[^\\.]*}",
            "/{p1:^(?!(?:api|sse|mcp|assets|error)$)[^\\.]*$}/{p2:[^\\.]*}/{p3:[^\\.]*}/{p4:[^\\.]*}",
            "/{p1:^(?!(?:api|sse|mcp|assets|error)$)[^\\.]*$}/{p2:[^\\.]*}/{p3:[^\\.]*}/{p4:[^\\.]*}/{p5:[^\\.]*}"
    })
    public String forward() {
        return "forward:/index.html";
    }
}
