/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.netflix.conductor.client.spring;

import org.conductoross.conductor.sdk.Conductor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

/**
 * Injects a workflow class as a stub whose calls start executions, also in a service that hosts no
 * workflows ({@code conductor.workflows.enabled=false}). A call waits for the result, for at most
 * {@code conductor.workflows.call-timeout} when it is set ({@code 30s}); {@code conductor.start(()
 * -> orders.process(order))} does not wait.
 */
@AutoConfiguration(after = ConductorClientAutoConfiguration.class)
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnBean(Conductor.class)
public class ConductorWorkflowStubAutoConfiguration {

    @Bean
    static WorkflowStubRegistrar conductorWorkflowStubRegistrar(Environment environment) {
        return new WorkflowStubRegistrar(environment);
    }
}
