package com.weatherhood.notification;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** APNs 요청 지연이 기존 기상청 수집 스케줄러를 막지 않도록 전용 스레드를 사용한다. */
@Configuration
class PushSchedulingConfiguration {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler pushScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("weather-push-");
        return scheduler;
    }
}
