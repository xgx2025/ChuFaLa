package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.model.vo.*;


import java.io.IOException;

import static org.mockito.Mockito.*;

/** M0 冻结输入与历史数据。 */
class HangzhouFixture {
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    JsonNode read(String name) throws IOException {
        return json.readTree(getClass().getResource("/m0/" + name + ".json"));
    }
}
