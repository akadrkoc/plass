package com.plass.booking;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/** Binding and validation of app.booking.* without a database or the full application context. */
@ExtendWith(OutputCaptureExtension.class)
class BookingPropertiesValidationTest {

    @Configuration
    @EnableConfigurationProperties(BookingProperties.class)
    static class Config {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class)
            .withPropertyValues(
                    "app.booking.hold-duration=10m",
                    "app.booking.max-seats-per-booking=6",
                    "app.booking.cancellation-cutoff=24h",
                    "app.booking.max-active-holds-per-user=3",
                    "app.booking.max-seats-per-user-per-event=6");

    @Test
    void validValuesBind() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            BookingProperties p = ctx.getBean(BookingProperties.class);
            assertThat(p.holdDuration()).isEqualTo(Duration.ofMinutes(10));
            assertThat(p.maxSeatsPerBooking()).isEqualTo(6);
            assertThat(p.cancellationCutoff()).isEqualTo(Duration.ofHours(24));
        });
    }

    @Test
    void zeroSeatsPerBookingFailsStartup() {
        runner.withPropertyValues("app.booking.max-seats-per-booking=0")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void negativeSeatsPerBookingFailsStartup() {
        runner.withPropertyValues("app.booking.max-seats-per-booking=-1")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void zeroHoldDurationFailsStartup() {
        runner.withPropertyValues("app.booking.hold-duration=0s")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void negativeHoldDurationFailsStartup() {
        runner.withPropertyValues("app.booking.hold-duration=-5m")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void missingHoldDurationFailsStartup() {
        new ApplicationContextRunner()
                .withUserConfiguration(Config.class)
                .withPropertyValues(
                        "app.booking.max-seats-per-booking=6",
                        "app.booking.cancellation-cutoff=24h",
                        "app.booking.max-active-holds-per-user=3",
                        "app.booking.max-seats-per-user-per-event=6")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void missingCancellationCutoffFailsStartup() {
        new ApplicationContextRunner()
                .withUserConfiguration(Config.class)
                .withPropertyValues(
                        "app.booking.hold-duration=10m",
                        "app.booking.max-seats-per-booking=6",
                        "app.booking.max-active-holds-per-user=3",
                        "app.booking.max-seats-per-user-per-event=6")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void negativeCancellationCutoffFailsStartup() {
        runner.withPropertyValues("app.booking.cancellation-cutoff=-1h")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void zeroCancellationCutoffBinds() {
        runner.withPropertyValues("app.booking.cancellation-cutoff=0s")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(BookingProperties.class).cancellationCutoff()).isEqualTo(Duration.ZERO);
                });
    }

    @Test
    void moreThan100SeatsPerBookingStartsButWarns(CapturedOutput output) {
        runner.withPropertyValues(
                        "app.booking.max-seats-per-booking=101",
                        "app.booking.max-seats-per-user-per-event=200")
                .run(ctx -> assertThat(ctx).hasNotFailed());

        assertThat(output).contains("above the request cap of 100");
    }

    @Test
    void exactly100SeatsPerBookingDoesNotWarnAboutTheRequestCap(CapturedOutput output) {
        runner.withPropertyValues(
                        "app.booking.max-seats-per-booking=100",
                        "app.booking.max-seats-per-user-per-event=200")
                .run(ctx -> assertThat(ctx).hasNotFailed());

        assertThat(output).doesNotContain("above the request cap");
    }
}
