/*
 * Copyright 2020 Conductor Authors.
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

import java.time.Duration;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowTimeoutException;
import org.conductoross.conductor.sdk.internal.WorkflowStubs;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.spring.stubs.StubsApplication;
import com.netflix.conductor.client.spring.stubs.StubsApplication.Caller;
import com.netflix.conductor.client.spring.stubs.StubsApplication.ComponentFlow;
import com.netflix.conductor.client.spring.stubs.StubsApplication.PlainFlow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Injected workflow classes, in a context whose workers run against an in-memory server. */
class ConductorWorkflowStubAutoConfigurationTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    static class Unrelated {
        @Workflow(name = "stubs_unrelated")
        public void run() {}
    }

    private DurableTestEnvironment server;

    @BeforeEach
    void start() {
        StubsApplication.RAN.clear();
        server = DurableTestEnvironment.inMemoryServer().workflows(Unrelated.class);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private ApplicationContextRunner runner() {
        ConductorClient client = server.conductor().client();
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConductorClientAutoConfiguration.class,
                        ConductorWorkerAutoConfiguration.class, ConductorWorkflowAutoConfiguration.class,
                        ConductorWorkflowStubAutoConfiguration.class))
                .withBean(ConductorClient.class, () -> client)
                .withPropertyValues("prefix=component", "conductor.workflows.call-timeout=20s")
                .withUserConfiguration(StubsApplication.class);
    }

    private static <T> T stub(ApplicationContext context, Class<T> type) {
        T bean = context.getBean(type);
        assertThat(bean).isInstanceOf(WorkflowStubs.Stub.class);
        return bean;
    }

    @Test
    void aWorkflowClassIsInjectedAsAStubWhetherOrNotItIsABean() {
        runner().run(context -> {
            Caller caller = context.getBean(Caller.class);
            assertThat(caller.component).isSameAs(stub(context, ComponentFlow.class))
                    .isSameAs(context.getBean("componentFlow"));
            assertThat(caller.component.run("a")).isEqualTo("component a");
            assertThat(caller.plain.run("b")).isEqualTo("plain b");
            assertThat(caller.declared.run("c")).isEqualTo("declared c");
            assertThat(StubsApplication.RAN).noneMatch(ran -> ran.equals("declared on " + Thread.currentThread().getName()));

            Conductor conductor = context.getBean(Conductor.class);
            assertThat(conductor.start(() -> caller.component.run("d")).result(WAIT)).isEqualTo("component d");
        });
    }

    @Test
    void theTasksAndListenersOfAWorkflowBeanRunOnItsObjectAndOnlyOnce() {
        runner().run(context -> {
            stub(context, ComponentFlow.class).run("a");
            assertThat(StubsApplication.RAN).containsExactly("event on ComponentFlow", "task on ComponentFlow");
            assertThatThrownBy(() -> stub(context, ComponentFlow.class).task("a"))
                    .isInstanceOf(UnsupportedOperationException.class);
        });
    }

    @Configuration
    static class OwnStub {
        @Bean
        PlainFlow plainFlow(Conductor conductor) {
            return conductor.proxy(PlainFlow.class, Duration.ofMillis(1));
        }
    }

    @Test
    void aStubTheApplicationDeclaresIsTheOneInjected() {
        runner().withUserConfiguration(OwnStub.class).run(context ->
                assertThatThrownBy(() -> context.getBean(Caller.class).plain.run("a"))
                        .isInstanceOf(WorkflowTimeoutException.class));
    }

    @Test
    void aServiceThatHostsNoWorkflowsStillStartsThem() {
        // hosted by another process, which registered it: init() returns before it has, and only a
        // start of the same Conductor waits for that
        server.conductor().register(PlainFlow.class);
        server.conductor().host().workflows(PlainFlow.class).startHosting();
        runner().withPropertyValues("conductor.workflows.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(ConductorWorkflowHost.class);
            assertThat(stub(context, PlainFlow.class).run("a")).isEqualTo("plain a");
        });
    }
}
