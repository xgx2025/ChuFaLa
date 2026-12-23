package com.hope.chufala;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPreferenceService;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.mapper.*;
import com.hope.chufala.service.impl.AiConversationServiceImpl;
import com.hope.chufala.service.impl.PlanHistoryServiceImpl;
import java.util.List;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 仅供 ChatReplayIT 在兼容包的 PropertiesLauncher 内运行，无 JUnit 或应用启动依赖。 */
public final class M6Readback {
    private static void inject(Object target, String name, Object value) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void require(boolean valid) {
        if (!valid) throw new AssertionError("兼容读取或接管失败");
    }

    public static void main(String[] args) throws Exception {
        require(args[0].matches("chat_test_[0-9a-f]{32}"));
        Class.forName("com.hope.chufala.agent.JavaChatEngine", false, M6Readback.class.getClassLoader());
        var user = Long.valueOf(args[1]);
        var json = new ObjectMapper().findAndRegisterModules();
        var factory = new MybatisSqlSessionFactoryBean();
        int port = Integer.parseInt(System.getenv("CHUFALA_TEST_MYSQL_PORT"));
        factory.setDataSource(new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + port + "/" + args[0],
                "root", System.getenv("CHUFALA_TEST_MYSQL_PASSWORD")));
        var session = new SqlSessionTemplate(factory.getObject());
        for (var type : List.of(PlanHistoryMapper.class, AiMessageMapper.class, AiConversationMapper.class,
                HotelBookingRequestMapper.class, TravelPreferenceMapper.class, HotelOrderMapper.class)) {
            session.getConfiguration().addMapper(type);
        }
        var history = new PlanHistoryServiceImpl();
        var plans = session.getMapper(PlanHistoryMapper.class);
        inject(history,"planHistoryMapper",plans);
        var latest = history.findByTaskId(args[2],user);
        require(latest.getVersion() == 5 && "python-v2".equals(latest.getPlanning().workflow()));
        var conversations = new AiConversationServiceImpl();
        inject(conversations,"aiMessageMapper",session.getMapper(AiMessageMapper.class));
        inject(conversations,"aiConversationMapper",session.getMapper(AiConversationMapper.class));
        inject(conversations,"bookings",session.getMapper(HotelBookingRequestMapper.class));
        inject(conversations,"trips",plans);
        inject(conversations,"json",json);
        var reply = conversations.getConversationById(Long.valueOf(args[3]),user).get(1);
        require("COMPLETED".equals(reply.getGenerationStatus()));
        var card = reply.getDrafts().get(0);
        require("123".equals(card.orderId()) && card.summary().totalPrice().intValueExact() == 600);
        require(user.equals(session.getMapper(HotelOrderMapper.class).selectOne(null).getUserId()));
        var prefs = new TravelPreferenceService(session.getMapper(TravelPreferenceMapper.class)).get(user);
        require(prefs.authorized() && prefs.tags().equals(List.of("休闲度假")));
        var connection = new LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        connection.afterPropertiesSet();
        var tasks = new RedisPlanTaskStore(new StringRedisTemplate(connection), json);
        try {
            require(tasks.reclaim(args[2]));
            var run = tasks.getTask(args[2]).execution();
            require(tasks.startTask(run) && tasks.completeTask(run,latest));
        } finally {
            tasks.stopHeartbeat();
            connection.destroy();
        }
        System.out.println("M6 readback and reconciliation passed");
    }
}
