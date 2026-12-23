package com.hope.chufala;

import cn.hutool.core.util.IdUtil;
import com.hope.chufala.security.EmailVerificationCodeService;
import com.hope.chufala.common.util.Gcj02DistanceCalculator;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.mq.MessageProducer;
import com.hope.chufala.agent.AgentService;
import com.hope.chufala.service.impl.HotelServiceImpl;

import com.hope.chufala.agent.tool.AttractionTools;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.text.DecimalFormat;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 应用级集成测试（需完整 Spring 上下文与外部依赖）。
 *
 * <p>覆盖景点/酒店查询、AI 规划流程与外部服务连通性；属手动运行的冒烟测试，
 * 依赖数据库、Redis、大模型等真实环境。
 *
 * @author 谢光湘
 */
@Slf4j
@org.junit.jupiter.api.Tag("external")
@SpringBootTest
public class ChufalaApplicationTest {
    @Autowired
    private MessageProducer messageProducer;

    @Autowired
    private IAttractionService attractionService;
    @Autowired
    private AgentService agentService;
    @Autowired
    private HotelServiceImpl hotelService;

    @Autowired
    private AttractionTools attractionTools;
    @Autowired
    private EmailVerificationCodeService emailVerificationCodeUtils;
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Test
    void contextProductMessage(){
        messageProducer.sendMessage("order.hotel.direct","order.hotel.key","xgx：hello world");
    }

    @Test
    void textArray(){
        int[] arr = new int[10];
        Class<?> clazz = arr.getClass();
        System.out.println(clazz.getTypeName());
    }

    @Test
    void testQueryAttraction(){
        List<AttractionInfoVO> list=attractionService.queryAttractionByCity("张家界");
        System.out.println(list);
    }

//    @Test
//    void testPlan(){
//        //获取当前日期
//        LocalDate now = LocalDate.now();
//        UserPlanDTO userPlanDTO = new UserPlanDTO();
//        userPlanDTO.setDestination("张家界");
//        userPlanDTO.setPeople("2");
//        userPlanDTO.setStartDate(now.toString());
//        userPlanDTO.setDayNum("3");
//        try {
//            TravelItineraryVO travelItinerary = agentService.planTravel(userPlanDTO,new SseEmitter(60L));
//            log.info("测试结果：{}",travelItinerary);
//        } catch (GraphStateException e) {
//            throw new RuntimeException(e);
//        }
//    }

    @Test
    void testGetNow(){
        LocalDate now = LocalDate.now();
        System.out.println(now.toString());
    }

    @Test
    void testCalculateDistance(){
        Double[] position1 = new Double[2];
        Double[] position2 = new Double[2];
        position1[0] = 110.488;
        position1[1] = 29.117;
        position2[0] = 110.535;
        position2[1] = 29.122;
        Double distance = Gcj02DistanceCalculator.calculateDistance(position1, position2);
        DecimalFormat df = new DecimalFormat("#.00");
        System.out.println(df.format(distance)+"km");
    }

    @Test
    void testQueryAttractionPosition(){
        Double[] position = attractionService.queryAttractionPositionById(1L);
        log.info("结果为");
        for(Double value : position) {
            System.out.print(value + " ");
        }
    }

    @Test
    void testCandidateHotel(){
        List<HotelInfoVO> hotelInfoList = hotelService.findHotelSimpleByCity("张家界");
        System.out.println(hotelInfoList);
    }

    @Test
    void testAttractionTool(){
        var result = attractionTools.searchAttractionsByKeyword("七十二");
        System.out.println("工具调用结果："+result);
    }

    @Test
    void testSendEmail(){
        emailVerificationCodeUtils.generateAndSendCode("test@example.com","123456");
    }
    @Test
    void testRedis(){
        stringRedisTemplate.opsForValue().set("test:key1","hello");
        stringRedisTemplate.opsForValue().set("test:key2","world");
        stringRedisTemplate.expire("test:key1",30L,TimeUnit.MINUTES);
        stringRedisTemplate.expire("test:key2",30L,TimeUnit.MINUTES);
        String s1 = stringRedisTemplate.opsForValue().get("test:key1");
        String s2 = stringRedisTemplate.opsForValue().get("test:key2");
        System.out.println("s1="+s1);
        System.out.println("s2="+s2);
        stringRedisTemplate.opsForHash().put("test:user:1","name","xgx");
        stringRedisTemplate.opsForHash().put("test:user:1","age","23");
        stringRedisTemplate.opsForHash().put("test:user:1","email","test@example.com");
        stringRedisTemplate.expire("test:user:1",30L, TimeUnit.MINUTES);
        String name = Optional.ofNullable(stringRedisTemplate.opsForHash().get("test:user:1","name")).map(Object::toString).orElse("");
        System.out.println("name="+name);
    }

    @Test
    void testGenerateId(){
        System.out.println(IdUtil.getSnowflakeNextId());
    }
    //116.016802,40.356188
}
