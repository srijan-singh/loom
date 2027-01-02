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
package com.loom.engine.agent;

/**
 * What an executor adds to one node's run: a note for its prompt, a check turn, and a permission
 * level that replaces the workflow's. Any part may be {@code null}.
 *
 * @param promptNote text added to the node's prompt, before its input
 * @param verifyPrompt sent in the same agent session once the node has answered; the reply to it
 *     becomes the node's result, and the session ends only after it
 * @param autoApprove what the node may do without asking, instead of the workflow's setting
 */
public record NodeBrief(String promptNote, String verifyPrompt, ApprovalLevel autoApprove) {

    public static final NodeBrief NONE = new NodeBrief(null, null, null);
}
