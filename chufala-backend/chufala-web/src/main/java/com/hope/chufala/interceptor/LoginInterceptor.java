package com.hope.chufala.interceptor;


import com.hope.chufala.security.JwtTokenService;
import com.hope.chufala.common.util.ThreadLocalUtils;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

/**
 * 登录拦截器。
 *
 * <p>从 Authorization 头解析 Bearer Token，校验通过后把 claims 放入
 * ThreadLocalUtils 供业务代码取当前用户；解析失败返回 401。
 * afterCompletion 中必须清除 ThreadLocal，否则线程复用会造成身份串号。
 *
 * @author 谢光湘
 */
@Slf4j
@Component
public class LoginInterceptor implements AsyncHandlerInterceptor {

    @Autowired
    private JwtTokenService jwtTokenUtils;

    @Override
    public void afterConcurrentHandlingStarted(@NotNull HttpServletRequest request,
            @NotNull HttpServletResponse response, @NotNull Object handler) {
        ThreadLocalUtils.remove();
    }

    /**
     * 请求前置校验：解析并缓存登录态。
     *
     * @param request  请求
     * @param response 响应（校验失败时置 401）
     * @param handler  处理器
     * @return 校验通过返回 true，否则 false
     * @throws Exception 处理异常
     */
    @Override
    public boolean preHandle(HttpServletRequest request, @NotNull HttpServletResponse response, @NotNull Object handler) throws Exception {
        String fullPath = request.getRequestURI();
        boolean interactive = fullPath.startsWith(request.getContextPath() + "/agent/interactive-plans");
        if (interactive) response.setHeader("Cache-Control", "no-store");
        String authorization = request.getHeader("Authorization");
        try{
            if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7))
                throw new IllegalArgumentException();
            String token =authorization.substring(7).trim();
            Claims claims = jwtTokenUtils.getClaimsFromAccessToken(token);
            if (claims.get("userId", Long.class) == null) throw new IllegalArgumentException();
            ThreadLocalUtils.set(claims);
            return true;
        }catch (Exception e){
            ThreadLocalUtils.remove();
            response.setStatus(401);
            if (interactive) {
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("""
                        {"code":401,"message":"请重新登录","data":{"reason":"unauthorized","status":null}}
                        """);
            }
            return false;
        }
    }

    /**
     * 请求完成后清除 ThreadLocal 中的登录态。
     *
     * @param request  请求
     * @param response 响应
     * @param handler  处理器
     * @param ex       处理过程中的异常
     * @throws Exception 处理异常
     */
    @Override
    public void afterCompletion(@NotNull HttpServletRequest request, @NotNull HttpServletResponse response, @NotNull Object handler, Exception ex) throws Exception {
        ThreadLocalUtils.remove();
    }
}
