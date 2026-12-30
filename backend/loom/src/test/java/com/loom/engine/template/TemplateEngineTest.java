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
package com.loom.engine.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.loom.domain.WorkflowDefinition;
import com.loom.domain.WorkflowEdge;
import com.loom.domain.WorkflowNode;
import com.loom.engine.graph.GraphResolver;
import org.junit.jupiter.api.Test;

class TemplateEngineTest {

    private static final List<List<String>> COMBOS =
            List.of(
                    List.of(),
                    List.of("GITHUB"),
                    List.of("JIRA"),
                    List.of("FIGMA"),
                    List.of("CANVA"),
                    List.of("GITHUB", "FIGMA"),
                    List.of("JIRA", "CANVA"),
                    List.of("GITHUB", "JIRA", "FIGMA", "CANVA"));

    private final TemplateEngine engine = new TemplateEngine(new TemplateLoader(), null, null);

    private static UserContext ctx(List<String> capabilities) {
        UserContext c = new UserContext();
        c.setCapabilities(capabilities);
        return c;
    }

    private static List<String> labels(WorkflowDefinition wf) {
        return wf.getNodes().stream().map(WorkflowNode::getLabel).toList();
    }

    @Test
    void uxDesignerWithGithubAndFigmaHasAllFourAgents() {
        WorkflowDefinition wf = engine.assemble("ux-designer", ctx(List.of("GITHUB", "FIGMA")));

        assertThat(labels(wf))
                .containsExactlyInAnyOrder(
                        "Supervisor", "IssueReaderAgent", "DesignContextAgent", "ValidationAgent");
        assertThat(wf.getEdges())
                .extracting(WorkflowEdge::getFromNodeId)
                .containsOnly("supervisor");
        assertThat(wf.getEdges()).hasSize(3);
        assertThat(wf.getName()).isEqualTo("UX Designer");
        assertThat(wf.getNodes()).allMatch(n -> n.getAgentDefinitionId() == null);
    }

    @Test
    void uxDesignerDropsNodesTheUserCannotUse() {
        assertThat(labels(engine.assemble("ux-designer", ctx(List.of("GITHUB")))))
                .containsExactlyInAnyOrder("Supervisor", "IssueReaderAgent", "ValidationAgent");
        assertThat(labels(engine.assemble("ux-designer", ctx(List.of()))))
                .containsExactlyInAnyOrder("Supervisor", "ValidationAgent");
        assertThat(labels(engine.assemble("ux-designer", null)))
                .containsExactlyInAnyOrder("Supervisor", "ValidationAgent");
    }

    @Test
    void everyTemplateAndCapabilityComboPassesGraphResolverWithDistinctPositions()
            throws Exception {
        GraphResolver resolver = new GraphResolver();
        for (TemplateDefinition t : new TemplateLoader().loadAll()) {
            for (List<String> combo : COMBOS) {
                WorkflowDefinition wf = engine.assemble(t.getId(), ctx(combo));
                resolver.resolve(wf);
                Set<String> positions = new HashSet<>();
                for (WorkflowNode n : wf.getNodes()) {
                    assertThat(positions.add(n.getPositionX() + "," + n.getPositionY()))
                            .as("%s %s position of %s", t.getId(), combo, n.getId())
                            .isTrue();
                }
                assertThat(wf.getEdges())
                        .allMatch(e -> e.getId() != null && e.getCondition() != null);
            }
        }
    }

    @Test
    void uxDesignerLayoutIsSupervisorTopWorkersMiddleValidationBottom() {
        WorkflowDefinition wf = engine.assemble("ux-designer", ctx(List.of("GITHUB", "FIGMA")));
        WorkflowNode supervisor = node(wf, "supervisor");
        WorkflowNode reader = node(wf, "issue-reader");
        WorkflowNode design = node(wf, "design-context");
        WorkflowNode validation = node(wf, "validation");

        assertThat(supervisor.getPositionY()).isLessThan(reader.getPositionY());
        assertThat(reader.getPositionY()).isEqualTo(design.getPositionY());
        assertThat(design.getPositionY()).isLessThan(validation.getPositionY());
        assertThat((reader.getPositionX() + design.getPositionX()) / 2)
                .isEqualTo(supervisor.getPositionX());
    }

    @Test
    void developerIsAStartToEndChainLeftToRight() {
        WorkflowDefinition wf = engine.assemble("developer", ctx(List.of()));

        assertThat(wf.getNodes())
                .extracting(WorkflowNode::getId)
                .containsExactly("start", "implementer", "reviewer", "end");
        assertThat(wf.getNodes()).extracting(WorkflowNode::getPositionY).containsOnly(0.0);
        assertThat(wf.getNodes())
                .extracting(WorkflowNode::getPositionX)
                .containsExactly(0.0, 1.0, 2.0, 3.0);
    }

    @Test
    void unknownTemplateThrows() {
        assertThatThrownBy(() -> engine.assemble("nope", ctx(List.of())))
                .isInstanceOf(TemplateNotFoundException.class);
    }

    private static WorkflowNode node(WorkflowDefinition wf, String id) {
        return wf.getNodes().stream().filter(n -> n.getId().equals(id)).findFirst().orElseThrow();
    }
}
