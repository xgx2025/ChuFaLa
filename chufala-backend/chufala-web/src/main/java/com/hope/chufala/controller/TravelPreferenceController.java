package com.hope.chufala.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.hope.chufala.agent.TravelPreferenceService;
import com.hope.chufala.common.constant.ResultCode;
import com.hope.chufala.common.model.vo.Result;
import com.hope.chufala.common.util.ThreadLocalUtils;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 登录账号的旅行偏好，身份只来自登录拦截器。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/agent/preferences")
public class TravelPreferenceController {
    private final TravelPreferenceService preferences;

    private long userId() {
        Claims claims = ThreadLocalUtils.get();
        return claims.get("userId", Long.class);
    }

    private ResponseEntity<Result> response(Object data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.ok(data));
    }

    @GetMapping
    public ResponseEntity<Result> get() {
        return response(preferences.get(userId()));
    }

    @PostMapping
    public ResponseEntity<Result> authorize(@RequestBody JsonNode body) {
        return response(preferences.save(userId(), body, true));
    }

    @PutMapping
    public ResponseEntity<Result> replace(@RequestBody JsonNode body) {
        return response(preferences.save(userId(), body, false));
    }

    @DeleteMapping
    public ResponseEntity<Result> revoke() {
        preferences.revoke(userId());
        return response(null);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result> invalid() {
        return ResponseEntity.badRequest().body(Result.fail(ResultCode.FAIL, "请明确授权并核对兴趣标签"));
    }

    @ExceptionHandler(TravelPreferenceService.Conflict.class)
    public ResponseEntity<Result> conflict() {
        return ResponseEntity.status(409).body(Result.fail(ResultCode.FAIL, "偏好已变化，请重新读取"));
    }
}
