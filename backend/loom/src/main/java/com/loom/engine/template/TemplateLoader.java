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

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Loads the built-in templates from {@code resources/templates/}. */
public class TemplateLoader {

    // A jar cannot be listed, so a new template is added here as well as under resources.
    private static final List<String> IDS = List.of("ux-designer", "developer");

    private final List<TemplateDefinition> templates;

    public TemplateLoader() {
        ObjectMapper json = new ObjectMapper();
        templates =
                IDS.stream()
                        .map(
                                id -> {
                                    try (InputStream in =
                                            TemplateLoader.class.getResourceAsStream(
                                                    "/templates/" + id + ".json")) {
                                        return json.readValue(in, TemplateDefinition.class);
                                    } catch (IOException e) {
                                        throw new IllegalStateException(
                                                "Could not load template " + id, e);
                                    }
                                })
                        .toList();
    }

    public List<TemplateDefinition> loadAll() {
        return templates;
    }

    public TemplateDefinition loadById(String id) {
        return templates.stream()
                .filter(t -> t.getId().equals(id))
                .findFirst()
                .orElseThrow(() -> new TemplateNotFoundException(id));
    }
}
