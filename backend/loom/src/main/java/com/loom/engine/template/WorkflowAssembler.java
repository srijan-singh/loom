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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.loom.domain.NodeType;
import com.loom.domain.WorkflowDefinition;
import com.loom.domain.WorkflowEdge;
import com.loom.domain.WorkflowNode;
import com.loom.domain.WorkflowType;

/** Turns a template and a {@link UserContext} into an unsaved graph. */
public class WorkflowAssembler {

    /** Metadata key holding {@code nodeId -> agentRole}, which {@code apply} turns into agents. */
    public static final String AGENT_ROLES = "agentRoles";

    /**
     * Mandatory nodes, plus each conditional node whose condition passes, deduped by id. Only
     * nodes, edges and metadata are set; positions are canvas grid units.
     */
    public WorkflowDefinition buildFromTemplate(TemplateDefinition template, UserContext ctx) {
        Map<String, TemplateNode> mandatory = new LinkedHashMap<>();
        for (TemplateNode n : template.getMandatoryNodes()) {
            mandatory.putIfAbsent(n.getId(), n);
        }
        Map<String, TemplateNode> conditional = new LinkedHashMap<>();
        Map<String, WorkflowEdge> edges = new LinkedHashMap<>();
        template.getMandatoryEdges().forEach(e -> addEdge(edges, e));
        for (ConditionalNode c : template.getConditionalNodes()) {
            if (c.getCondition().evaluate(ctx) && !mandatory.containsKey(c.getNode().getId())) {
                conditional.putIfAbsent(c.getNode().getId(), c.getNode());
                c.getEdges().forEach(e -> addEdge(edges, e));
            }
        }

        // SUPERVISOR: supervisor on top, conditional workers in the middle, the rest below.
        // CHAIN: one row, in template order.
        List<List<TemplateNode>> rows = new ArrayList<>();
        if (template.getWorkflowType() == WorkflowType.CHAIN) {
            List<TemplateNode> all = new ArrayList<>(mandatory.values());
            all.addAll(conditional.values());
            rows.add(all);
        } else {
            rows.add(
                    mandatory.values().stream()
                            .filter(n -> n.getNodeType() == NodeType.SUPERVISOR)
                            .toList());
            rows.add(new ArrayList<>(conditional.values()));
            rows.add(
                    mandatory.values().stream()
                            .filter(n -> n.getNodeType() != NodeType.SUPERVISOR)
                            .toList());
            rows.removeIf(List::isEmpty);
        }

        int width = rows.stream().mapToInt(List::size).max().orElse(0);
        List<WorkflowNode> nodes = new ArrayList<>();
        Map<String, Object> roles = new LinkedHashMap<>();
        for (int y = 0; y < rows.size(); y++) {
            List<TemplateNode> row = rows.get(y);
            for (int i = 0; i < row.size(); i++) {
                TemplateNode t = row.get(i);
                WorkflowNode node = new WorkflowNode();
                node.setId(t.getId());
                node.setLabel(t.getLabel());
                node.setNodeType(t.getNodeType());
                node.setPositionX((width - row.size()) / 2.0 + i);
                node.setPositionY(y);
                nodes.add(node);
                if (t.getAgentRole() != null) {
                    roles.put(t.getId(), t.getAgentRole());
                }
            }
        }

        WorkflowDefinition wf = new WorkflowDefinition();
        wf.setNodes(nodes);
        wf.setEdges(new ArrayList<>(edges.values()));
        wf.setMetadata(Map.of(AGENT_ROLES, roles));
        return wf;
    }

    private static void addEdge(Map<String, WorkflowEdge> edges, TemplateEdge t) {
        WorkflowEdge edge = new WorkflowEdge();
        edge.setId(t.getFromNodeId() + "->" + t.getToNodeId());
        edge.setFromNodeId(t.getFromNodeId());
        edge.setToNodeId(t.getToNodeId());
        edge.setCondition(t.getCondition());
        edges.putIfAbsent(edge.getId(), edge);
    }
}
