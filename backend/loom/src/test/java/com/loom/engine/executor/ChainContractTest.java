/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.loom.engine.executor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import com.loom.domain.EdgeCondition;
import com.loom.domain.NodeType;
import com.loom.domain.WorkflowEdge;
import com.loom.domain.WorkflowNode;
import com.loom.engine.agent.NodeBrief;
import com.loom.engine.graph.ExecutionPlan;
import org.junit.jupiter.api.Test;

class ChainContractTest {

    private static WorkflowNode node(String id) {
        WorkflowNode n = new WorkflowNode();
        n.setId(id);
        n.setNodeType(NodeType.WORKER);
        return n;
    }

    private static ExecutionPlan plan(WorkflowNode a, WorkflowNode b, WorkflowEdge e) {
        return new ExecutionPlan(
                List.of(a, b), Map.of(a.getId(), a, b.getId(), b), Map.of(a.getId(), List.of(e)));
    }

    private static WorkflowEdge edge(String contract, boolean verify, EdgeCondition condition) {
        WorkflowEdge e = new WorkflowEdge();
        e.setFromNodeId("a");
        e.setToNodeId("b");
        e.setCondition(condition);
        e.setContract(contract);
        e.setVerifyContract(verify);
        return e;
    }

    @Test
    void bothSidesAreToldTheFormatAndOnlyThePredecessorChecksIt() {
        WorkflowNode a = node("a");
        WorkflowNode b = node("b");
        ExecutionPlan plan = plan(a, b, edge("JSON with key x", true, EdgeCondition.ON_SUCCESS));

        NodeBrief first = ChainExecutor.briefFor(plan, a);
        NodeBrief second = ChainExecutor.briefFor(plan, b);

        assertThat(first.promptNote())
                .contains("expects it in this format")
                .contains("JSON with key x");
        assertThat(first.verifyPrompt()).contains("format only").contains("JSON with key x");
        assertThat(second.promptNote()).contains("comes from").contains("JSON with key x");
        assertThat(second.verifyPrompt()).isNull();
    }

    @Test
    void noContractOrNoFlagMeansNoNoteOrNoCheck() {
        WorkflowNode a = node("a");
        WorkflowNode b = node("b");

        assertThat(ChainExecutor.briefFor(plan(a, b, edge(null, true, EdgeCondition.ALWAYS)), a))
                .isEqualTo(NodeBrief.NONE);
        assertThat(
                        ChainExecutor.briefFor(
                                        plan(a, b, edge("x", false, EdgeCondition.ALWAYS)), a)
                                .verifyPrompt())
                .isNull();
        assertThat(
                        ChainExecutor.briefFor(
                                        plan(a, b, edge("x", true, EdgeCondition.ON_FAILURE)), a)
                                .verifyPrompt())
                .isNull();
    }
}
