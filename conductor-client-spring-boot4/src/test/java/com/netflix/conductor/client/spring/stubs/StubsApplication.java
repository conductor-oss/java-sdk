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
package com.netflix.conductor.client.spring.stubs;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.conductoross.conductor.sdk.Workflow;
import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/** An application with a workflow class of each kind, injected into {@link Caller}. */
@Configuration
@AutoConfigurationPackage
@ComponentScan
public class StubsApplication {

    /** What ran, on which class of object. */
    public static final List<String> RAN = new CopyOnWriteArrayList<>();

    /** A bean with the workflow and its task. */
    @Component("componentFlow")
    public static class ComponentFlow {
        private final Environment environment;

        public ComponentFlow(Environment environment) {
            this.environment = environment;
        }

        @EventListener
        public void refreshed(ContextRefreshedEvent event) {
            RAN.add("event on " + getClass().getSimpleName());
        }

        @WorkerTask("stubs_component_task")
        public String task(@InputParam("in") String in) {
            RAN.add("task on " + getClass().getSimpleName());
            return environment.getProperty("prefix") + " " + in;
        }

        @Workflow(name = "stubs_component")
        public String run(@InputParam("in") String in) {
            return task(in);
        }
    }

    /** Not a bean. */
    public static class PlainFlow {
        @WorkerTask("stubs_plain_task")
        public String task(@InputParam("in") String in) {
            return "plain " + in;
        }

        @Workflow(name = "stubs_plain")
        public String run(@InputParam("in") String in) {
            return task(in);
        }
    }

    /** Made by a {@code @Bean} method. */
    public static class DeclaredFlow {
        @Workflow(name = "stubs_declared")
        public String run(@InputParam("in") String in) {
            RAN.add("declared on " + Thread.currentThread().getName());
            return "declared " + in;
        }
    }

    @Bean
    DeclaredFlow declaredFlow() {
        return new DeclaredFlow();
    }

    @Component
    public static class Caller {
        public final ComponentFlow component;
        public final PlainFlow plain;
        public final DeclaredFlow declared;

        public Caller(ComponentFlow component, PlainFlow plain, DeclaredFlow declared) {
            this.component = component;
            this.plain = plain;
            this.declared = declared;
        }
    }
}
