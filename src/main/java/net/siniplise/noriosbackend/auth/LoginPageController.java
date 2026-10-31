package net.siniplise.noriosbackend.auth;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 登录页本体：{@code GET /login} → {@code static/login.html}。
 *
 * <p>与 {@code AdminUiController} 同样的理由：静态资源按文件名找，`/login.html` 能开、
 * `/login` 不行；显式映射一次，地址才干净。
 *
 * <p>⚠ `LoginGate` 的放行清单里必须有 `/login` 与 `/login.html`，
 * 否则这个页面自己也会被 302 到它自己（死循环）。
 */
@RestController
public class LoginPageController {

    @GetMapping(value = LoginGate.LOGIN_PATH, produces = MediaType.TEXT_HTML_VALUE)
    public Mono<Resource> page() {
        return Mono.just(new ClassPathResource("static/login.html"));
    }
}
