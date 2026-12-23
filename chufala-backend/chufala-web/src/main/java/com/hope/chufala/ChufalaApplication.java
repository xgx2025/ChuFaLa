package com.hope.chufala;

import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;


/** 启动业务服务、消息监听和任务调度。 */
@SpringBootApplication
@EnableRabbit
@EnableAsync
@EnableScheduling
public class ChufalaApplication {
    public static void main(String[] args) {
        SpringApplication.run(ChufalaApplication.class, args);
    }

}


