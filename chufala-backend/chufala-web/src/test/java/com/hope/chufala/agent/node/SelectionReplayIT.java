package com.hope.chufala.agent.node;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 由 chufala-ai/tests/replay.py 启动隔离的真实 HTTP 服务后显式执行。 */
class SelectionReplayIT extends PlanningEntryFixture {
    @ParameterizedTest
    @ValueSource(strings = {"hangzhou", "short", "duplicate", "unknown", "no-tips", "format", "timeout"})
    void pythonSelection(String scenario) throws Exception {
        int port = Integer.parseInt(System.getenv("CHUFALA_TEST_AI_PORT"));
        replay(scenario, port);
    }
}
