package com.hope.chufala;

import com.hope.chufala.mapper.HotelMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CityCandidateMapperTest {
    @Test
    void bothEntrypointsFilterCityAndBreakTies() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:cities;MODE=MySQL;DB_CLOSE_DELAY=-1");
        var sql = new JdbcTemplate(db);
        sql.execute("CREATE TABLE hotel(id BIGINT, name VARCHAR, city VARCHAR, price DECIMAL, overall_rating DECIMAL)");
        sql.execute("CREATE TABLE hotel_image(hotel_id BIGINT, sort_order INT, image VARCHAR)");
        sql.execute("INSERT INTO hotel VALUES (3,'甲','杭州',300,5),(1,'乙','上海',200,5),(2,'丙','杭州',300,5)");
        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String resource = "/com/hope/chufala/mapper/HotelMapper.xml";
        try (var input = getClass().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
        }
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession()) {
            var mapper = session.getMapper(HotelMapper.class);
            for (var results : List.of(mapper.findHotelByCity("杭州"), mapper.findHotelSimpleByCity("杭州"))) {
                assertEquals(List.of(2L, 3L), results.stream().map(h -> h.getId()).toList());
            }
        }
        var plan = new UserPlanDTO(" ", 2, LocalDate.now(), 1, List.of(), 500.0);
        assertThrows(IllegalArgumentException.class, plan::validate);
    }
}
