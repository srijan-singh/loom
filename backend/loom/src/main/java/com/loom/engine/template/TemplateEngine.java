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
import java.util.List;
import java.util.Map;

import com.loom.domain.AgentDefinition;
import com.loom.domain.NodeType;
import com.loom.domain.WorkflowCreatedBy;
import com.loom.domain.WorkflowDefinition;
import com.loom.domain.WorkflowNode;
import com.loom.storage.repository.AgentRepository;
import com.loom.storage.repository.WorkflowRepository;

public class TemplateEngine {

    private final TemplateLoader loader;
    private final WorkflowAssembler assembler = new WorkflowAssembler();
    private final AgentRepository agentRepository;
    private final WorkflowRepository workflowRepository;

    public TemplateEngine(
            TemplateLoader loader,
            AgentRepository agentRepository,
            WorkflowRepository workflowRepository) {
        this.loader = loader;
        this.agentRepository = agentRepository;
        this.workflowRepository = workflowRepository;
    }

    /** An unsaved workflow whose nodes have no {@code agentDefinitionId}. */
    public WorkflowDefinition assemble(String templateId, UserContext userContext) {
        TemplateDefinition template = loader.loadById(templateId);
        WorkflowDefinition wf =
                assembler.buildFromTemplate(
                        template, userContext == null ? new UserContext() : userContext);
        wf.setType(template.getWorkflowType());
        wf.setCreatedBy(WorkflowCreatedBy.TEMPLATE);
        wf.setName(template.getName());
        return wf;
    }

    /**
     * Assembles, creates one agent definition per agent node, saves the workflow and links it to
     * the workspace. If a step fails, what was created is removed again.
     */
    public WorkflowDefinition apply(
            String templateId, String workspaceId, UserContext userContext) {
        WorkflowDefinition wf = assemble(templateId, userContext);
        Map<?, ?> roles = (Map<?, ?>) wf.getMetadata().get(WorkflowAssembler.AGENT_ROLES);
        long now = System.currentTimeMillis();
        List<AgentDefinition> created = new ArrayList<>();
        try {
            for (WorkflowNode node : wf.getNodes()) {
                if (node.getNodeType() == NodeType.START || node.getNodeType() == NodeType.END) {
                    continue;
                }
                AgentDefinition agent = new AgentDefinition();
                agent.setName(node.getLabel());
                agent.setRoleDescription((String) roles.get(node.getId()));
                agent.setCreatedAt(now);
                agent.setUpdatedAt(now);
                agentRepository.save(agent);
                created.add(agent);
                node.setAgentDefinitionId(agent.getId());
            }
            wf.setCreatedAt(now);
            wf.setUpdatedAt(now);
            workflowRepository.save(wf);
            workflowRepository.linkWorkspace(workspaceId, wf.getId());
            return wf;
        } catch (RuntimeException e) {
            workflowRepository.delete(wf.getId());
            created.forEach(a -> agentRepository.delete(a.getId()));
            throw e;
        }
    }
}
