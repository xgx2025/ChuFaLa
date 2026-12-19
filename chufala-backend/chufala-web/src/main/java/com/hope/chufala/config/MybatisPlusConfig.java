package com.hope.chufala.config;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.logging.stdout.StdOutImpl;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 配置。
 *
 * <p>注册分页插件，使 selectPage 等分页方法生效（未注册时分页参数会被忽略）。
 *
 * @author 谢光湘
 */
@Configuration
public class MybatisPlusConfig {

    /** 避免旧配置中的 StdOutImpl 将聊天正文、草稿与附件地址直接打印到控制台。 */
    @Bean
    public ConfigurationCustomizer privateSqlParameters() {
        return configuration -> {
            if (StdOutImpl.class.equals(configuration.getLogImpl())) {
                configuration.setLogImpl(NoLoggingImpl.class);
            }
        };
    }

    /**
     * 注册 MyBatis-Plus 分页拦截器。
     *
     * @return 拦截器
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor());
        return interceptor;
    }
}
