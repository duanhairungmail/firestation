package cn.firestation.query;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** V1.1 以站端 UTC+8 秒为单位。对外结束秒包含在内，内部统一转为排他上界。 */
record PartnerRequest(HttpServletRequest request) {
    private static final ZoneOffset ZONE = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    static ResponseStatusException invalid() { return new ResponseStatusException(BAD_REQUEST); }

    void only(String... names) {
        var allowed = Set.of(names);
        request.getParameterMap().forEach((key, values) -> {
            if (!allowed.contains(key) || values.length != 1 || values[0].isBlank() || values[0].length() > 1024)
                throw invalid();
        });
    }

    String get(String key) { return request.getParameter(key); }
    String required(String key) {
        String value = get(key);
        if (value == null || value.isBlank()) throw invalid();
        return value;
    }

    String trace() { return (String) request.getAttribute("requestTraceId"); }

    int positive(String key, int fallback, int max) {
        long value = StationController.number(request, key, fallback);
        if (value < 1 || value > max) throw invalid();
        return (int)value;
    }
    int size() { return positive("pageSize",20,100); }
    int page() { return positive("page",1,100000000); }
    long offset() { return (page()-1L)*size(); }

    static String time(Long ms) {
        return ms == null ? null : DATE.format(Instant.ofEpochMilli(ms).atOffset(ZONE));
    }

    long date(String key) {
        try {
            long ms = LocalDateTime.parse(required(key), DATE).toInstant(ZONE).toEpochMilli();
            if (ms < 0) throw invalid();
            return ms;
        } catch (DateTimeParseException e) {
            throw invalid();
        }
    }

    record Window(long from, long to) {}
    Window window(boolean required) {
        long from = required || get("beginDate") != null ? date("beginDate") : 0;
        long to = required || get("endDate") != null ? date("endDate")+1000 : Long.MAX_VALUE;
        if (from >= to) throw invalid();
        return new Window(from,to);
    }

    static Map<String,Object> page(long count,List<?> rows) {
        return Map.of("code",0,"totalCount",count,"Data",rows);
    }
}
