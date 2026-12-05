package com.gdamiens.website.controller.v2;

import com.gdamiens.website.usage.TelemetryRecorder;
import com.gdamiens.website.usage.UsageFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Technical counts the apps send every few minutes (features used, errors, timings): added to the day's sums over
 * every device, never kept per device or person ({@link TelemetryRecorder})
 */
@RestController
@RequestMapping("/api/v2")
public class TelemetryController {

    private final TelemetryRecorder recorder;

    public TelemetryController(TelemetryRecorder recorder) {
        this.recorder = recorder;
    }

    @PostMapping("/telemetry")
    @Operation(summary = "Adds the app's technical counts to the day's sums: features used, errors (type and place in the app's code), timings in ms",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ResponseEntity<Void> record(@RequestBody TelemetryRecorder.Batch batch,
                                       @RequestHeader(name = UsageFilter.VERSION_HEADER, required = false) String version) {
        recorder.record(UsageFilter.headerValue(version), batch);
        return ResponseEntity.noContent().build();
    }
}
