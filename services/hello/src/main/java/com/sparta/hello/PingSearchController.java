package com.sparta.hello;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PLT-09 AC-9 demo (throwaway, never merged): a query built from the request text, which Sonar must reject. */
@RestController
class PingSearchController {

    private final JdbcTemplate jdbc;

    PingSearchController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/hello/pings/search")
    List<Map<String, Object>> search(@RequestParam String text) {
        return jdbc.queryForList("select id, message from hello_ping where message like '%" + text + "%'");
    }
}
