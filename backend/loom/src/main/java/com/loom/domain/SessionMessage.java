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
package com.loom.domain;

import lombok.Data;

import java.util.UUID;

/**
 * One entry of a supervisor workflow's log. {@code kind} is {@code decision} (supervisor to
 * workers), {@code answer} (worker to supervisor), {@code note} (user to supervisor), {@code
 * review} (a decision held for the user), or {@code approved} / {@code override} (the user's answer
 * to a review).
 */
@Data
public class SessionMessage {

    private String id = UUID.randomUUID().toString();
    private String sessionId;
    private long createdAt = System.currentTimeMillis();
    private String sender;
    private String recipient;
    private String kind;
    private String text;
}
