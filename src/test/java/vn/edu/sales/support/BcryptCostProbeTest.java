package vn.edu.sales.support;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Measurement helper for the BCrypt cost analysis, not a regression test: it only runs when started with
 * {@code -Dbcrypt.probe=true}. It times the application's own PasswordEncoder, so the numbers follow the
 * cost factor in SecurityConfig. Run it on the same Kaggle CPU as the load tests, e.g.
 * {@code ./mvnw -Dbcrypt.probe=true -Dtest=BcryptCostProbeTest test}.
 */
@EnabledIfSystemProperty(named = "bcrypt.probe", matches = "true")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:c35-bcrypt-probe;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class BcryptCostProbeTest {
    private static final int WARM_UP = 10;
    private static final int SAMPLES = 50;

    @Autowired PasswordEncoder encoder;

    @Test
    void measuresOneBcryptVerification() {
        String hash = encoder.encode("ProbePassword@123");
        for (int i = 0; i < WARM_UP; i++) encoder.matches("ProbePassword@123", hash);

        double[] millis = new double[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            long start = System.nanoTime();
            encoder.matches("ProbePassword@123", hash);
            millis[i] = (System.nanoTime() - start) / 1_000_000.0;
        }
        Arrays.sort(millis);
        double median = millis[SAMPLES / 2];
        double p95 = millis[(int) Math.ceil(SAMPLES * 0.95) - 1];

        System.out.printf("BCRYPT PROBE hash=%s samples=%d median=%.1f ms p95=%.1f ms max=%.1f ms "
                        + "=> about %.0f logins/s per CPU thread, %.0f logins/s on %d threads%n",
                hash.substring(0, 7), SAMPLES, median, p95, millis[SAMPLES - 1], 1000 / median,
                1000 / median * Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().availableProcessors());
        assertThat(median).isPositive();
    }
}