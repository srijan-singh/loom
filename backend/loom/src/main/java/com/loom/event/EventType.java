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
package com.loom.event;

public enum EventType {
    SESSION_STARTED,
    SESSION_COMPLETED,
    SESSION_FAILED,
    NODE_WAITING,
    NODE_QUEUED,
    NODE_RUNNING,
    NODE_COMPLETED,
    NODE_FAILED,
    AGENT_TOKEN,
    AGENT_TOOL_CALL,
    AGENT_TOOL_RESULT,
    AGENT_PERMISSION_REQUEST,
    AGENT_PERMISSION_RESOLVED,
    /** Sent to each newly attached client: every permission request still pending. */
    AGENT_PERMISSIONS_SYNC,
    AGENT_REPORT_WRITTEN,
    /** One entry of a supervisor workflow's log: see {@code SessionMessage}. */
    SUPERVISOR_MESSAGE,
    WORKFLOW_STATE_CHANGE
}
