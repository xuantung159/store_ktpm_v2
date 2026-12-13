package vn.edu.sales.api.system;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import vn.edu.sales.application.port.out.AuthUserCache;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.infrastructure.cache.CachedUserRepository;

import static org.assertj.core.api.Assertions.assertThat;

/** With no cache property the wiring must be the Phase 1 one: the plain repository, no decorator. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:c35-auth-cache-defaults;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class AuthUserCacheDefaultsTest {
    @Autowired AuthUserCache cache;
    @Autowired ApplicationContext context;

    @Test
    void authUserCacheIsOffByDefault() {
        assertThat(cache).isSameAs(AuthUserCache.NONE);
        assertThat(context.getBeansOfType(UserRepository.class).values())
                .hasSize(1)
                .noneMatch(bean -> bean instanceof CachedUserRepository);
    }
}