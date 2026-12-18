package local.firestation.station;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class StationController {
    private final StationService station;

    StationController(StationService station) {
        this.station = station;
    }

    @GetMapping("/station")
    StationService.Snapshot status() {
        return station.snapshot();
    }

    @GetMapping("/modules/{module}")
    ModuleStatus module(@PathVariable String module) {
        var current = station.snapshot();
        if (!current.modules().contains(module)) {
            throw new ModuleUnavailable();
        }
        return new ModuleStatus(module, current.state());
    }

    record ModuleStatus(String module, StationService.State state) {}
    static class ModuleUnavailable extends RuntimeException {}
}

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(StationController.ModuleUnavailable.class)
    ProblemDetail unavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "本站未开放该模块");
    }
}
