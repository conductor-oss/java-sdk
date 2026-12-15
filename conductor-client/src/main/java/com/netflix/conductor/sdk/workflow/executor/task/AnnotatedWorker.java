/*
 * Copyright 2021 Conductor Authors.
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
package com.netflix.conductor.sdk.workflow.executor.task;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.*;

import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;

import com.netflix.conductor.client.worker.Worker;
import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.sdk.workflow.def.tasks.DynamicFork;
import com.netflix.conductor.sdk.workflow.def.tasks.DynamicForkInput;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkflowInstanceIdInputParam;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Slf4j
public class AnnotatedWorker implements Worker {

    private final String name;

    private final Method workerMethod;

    private final Object obj;

    private final ObjectMapper om = new ObjectMapperProvider().getObjectMapper();

    private int pollingInterval = 100;

    /** The worker id reported with this worker's polls and results; null for the machine's host name. */
    private String identity;

    private final Set<TaskResult.Status> failedStatuses =
            Set.of(TaskResult.Status.FAILED, TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);

    public AnnotatedWorker(String name, Method workerMethod, Object obj) {
        this.name = name;
        this.workerMethod = workerMethod;
        this.obj = obj;
        // The shared ObjectMapperProvider mapper is immutable in Jackson 3 and already
        // disables FAIL_ON_UNKNOWN_PROPERTIES, so no per-worker reconfiguration is needed.
    }

    @Override
    public String getTaskDefName() {
        return name;
    }

    @Override
    public TaskResult execute(Task task) {
        TaskResult result = null;
        try {
            TaskContext context = TaskContext.set(task);
            Object[] parameters = getInvocationParameters(task);
            Object invocationResult = workerMethod.invoke(obj, parameters);
            result = setValue(invocationResult, context.getTaskResult());
            if (!failedStatuses.contains(result.getStatus())
                    && result.getCallbackAfterSeconds() > 0) {
                result.setStatus(TaskResult.Status.IN_PROGRESS);
            }
        } catch (InvocationTargetException invocationTargetException) {
            if (result == null) {
                result = new TaskResult(task);
            }
            Throwable e = invocationTargetException.getCause();
            e.printStackTrace();
            if (e instanceof NonRetryableException) {
                result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
            } else {
                result.setStatus(TaskResult.Status.FAILED);
            }

            result.setReasonForIncompletion(e.getMessage());
            StringBuilder stackTrace = new StringBuilder();
            for (StackTraceElement stackTraceElement : e.getStackTrace()) {
                String className = stackTraceElement.getClassName();
                if (className.startsWith("jdk.")
                        || className.startsWith(AnnotatedWorker.class.getName())) {
                    break;
                }
                stackTrace.append(stackTraceElement);
                stackTrace.append("\n");
            }
            result.log(stackTrace.toString());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        return result;
    }

    private Object[] getInvocationParameters(Task task) {
        Class<?>[] parameterTypes = workerMethod.getParameterTypes();
        Parameter[] parameters = workerMethod.getParameters();

        if (parameterTypes.length == 1 && parameterTypes[0].equals(Task.class)) {
            return new Object[]{task};
        } else if (parameterTypes.length == 1 && parameterTypes[0].equals(Map.class) && !calledByNativeWorkflow(task)) {
            // the whole input; a native workflow sends the map under its parameter's name, as it
            // sends every argument, and it is bound from there like any other parameter
            return new Object[]{task.getInputData()};
        }

        return getParameters(task, parameterTypes, parameters);
    }

    private Object[] getParameters(Task task, Class<?>[] parameterTypes, Parameter[] parameters) {
        Annotation[][] parameterAnnotations = workerMethod.getParameterAnnotations();
        Object[] values = new Object[parameterTypes.length];
        for (int i = 0; i < parameterTypes.length; i++) {
            Annotation[] paramAnnotation = parameterAnnotations[i];
            if (containsWorkflowInstanceIdInputParamAnnotation(paramAnnotation)) {
                validateParameterForWorkflowInstanceId(parameters[i]);
                values[i] = task.getWorkflowInstanceId();
            } else if (paramAnnotation.length > 0) {
                Type type = parameters[i].getParameterizedType();
                Class<?> parameterType = parameterTypes[i];
                values[i] = getInputValue(task, parameterType, type, paramAnnotation);
            } else if (parameters[i].isNamePresent()
                    && task.getInputData().containsKey(parameters[i].getName())
                    && (calledByNativeWorkflow(task) || !bindsWholeInput(parameters[i]))) {
                // Compiled with -parameters and the input has a key with the parameter's name:
                // bind that value. A native workflow sends every argument under its parameter's
                // name. From any other workflow only a parameter that could not hold the whole
                // input (a string, a number, a list) binds this way: an object parameter keeps
                // binding the whole input, as it always has, also when one of the object's fields
                // has the parameter's name.
                values[i] = convertNamed(task.getInputData().get(parameters[i].getName()), parameters[i]);
            } else if (parameters[i].isNamePresent() && calledByNativeWorkflow(task)) {
                // A native workflow sends every argument under its parameter's name and leaves a
                // null one out: the argument was null, never the whole input
                values[i] = convertNamed(null, parameters[i]);
            } else {
                values[i] = convertValue(task.getInputData(), parameterTypes[i]);
            }
        }

        return values;
    }

    private boolean containsWorkflowInstanceIdInputParamAnnotation(Annotation[] annotations) {
        return Arrays.stream(annotations)
                .map(Annotation::annotationType)
                .anyMatch(WorkflowInstanceIdInputParam.class::equals);
    }

    private void validateParameterForWorkflowInstanceId(Parameter parameter) {
        if (!parameter.getType().equals(String.class)) {
            throw new IllegalArgumentException(
                    "Parameter " + parameter + " is annotated with " + WorkflowInstanceIdInputParam.class.getSimpleName() +
                            " but is not of type " + String.class.getSimpleName() + ".");
        }
    }

    private Object getInputValue(
            Task task, Class<?> parameterType, Type type, Annotation[] paramAnnotation) {
        InputParam ip = findInputParamAnnotation(paramAnnotation);

        if (ip == null) {
            return convertValue(task.getInputData(), parameterType);
        }

        final String name = ip.value();
        final Object value = task.getInputData().get(name);
        if (value == null) {
            return null;
        }

        if (List.class.isAssignableFrom(parameterType)) {
            List<?> list = om.convertValue(value, List.class);
            if (type instanceof ParameterizedType) {
                ParameterizedType parameterizedType = (ParameterizedType) type;
                Class<?> typeOfParameter = (Class<?>) parameterizedType.getActualTypeArguments()[0];
                List<Object> parameterizedList = new ArrayList<>();
                for (Object item : list) {
                    parameterizedList.add(convertValue(item, typeOfParameter));
                }

                return parameterizedList;
            } else {
                return list;
            }
        } else {
            return convertValue(value, parameterType);
        }
    }

    /**
     * Whether a native or a compiled workflow scheduled the task: both send each argument under its
     * parameter's name. A native call's entry names the lane of the code that called it; a compiled
     * call's entry, which must not carry a lane, says {@code arguments: byName}.
     */
    private static boolean calledByNativeWorkflow(Task task) {
        WorkflowTask entry = task.getWorkflowTask();
        if (entry == null || entry.getMetadata() == null) {
            return false;
        }
        Map<String, Object> metadata = entry.getMetadata();
        return metadata.get("lane") != null || Entries.BY_NAME.equals(metadata.get(Entries.ARGUMENTS));
    }

    /** Whether the whole input, a JSON object, could be bound to this parameter. */
    private static boolean bindsWholeInput(Parameter parameter) {
        return !Json.isWrapped(parameter.getParameterizedType());
    }

    private Object convertNamed(Object value, Parameter parameter) {
        if (value == null) {
            return parameter.getType().isPrimitive() ? convertValue(0, parameter.getType()) : null;
        }
        return om.convertValue(value, om.getTypeFactory().constructType(parameter.getParameterizedType()));
    }

    private Object convertValue(Object source, Class<?> targetType) {
        JsonNode tree = om.valueToTree(source);
        try (JsonParser parser = om.treeAsTokens(tree)) {
            return om.readerFor(targetType).readValue(parser);
        } catch (JacksonException e) {
            throw new RuntimeException("Failed to bind task input to " + targetType.getName(), e);
        }
    }

    private static InputParam findInputParamAnnotation(Annotation[] paramAnnotation) {
        return (InputParam)
                Arrays.stream(paramAnnotation)
                        .filter(ann -> ann.annotationType().equals(InputParam.class))
                        .findFirst()
                        .orElse(null);
    }

    private TaskResult setValue(Object invocationResult, TaskResult result) {

        if (invocationResult == null) {
            result.setStatus(TaskResult.Status.COMPLETED);
            return result;
        }

        OutputParam opAnnotation =
                workerMethod.getAnnotatedReturnType().getAnnotation(OutputParam.class);
        if (opAnnotation != null) {

            String name = opAnnotation.value();
            result.getOutputData().put(name, invocationResult);
            result.setStatus(TaskResult.Status.COMPLETED);
            return result;

        } else if (invocationResult instanceof TaskResult) {

            return (TaskResult) invocationResult;

        } else if (invocationResult instanceof Map) {
            Map resultAsMap = (Map) invocationResult;
            result.getOutputData().putAll(resultAsMap);
            result.setStatus(TaskResult.Status.COMPLETED);
            return result;
        } else if (invocationResult instanceof String
                || invocationResult instanceof Number
                || invocationResult instanceof Boolean) {
            result.getOutputData().put("result", invocationResult);
            result.setStatus(TaskResult.Status.COMPLETED);
            return result;
        } else if (invocationResult instanceof List) {

            List resultAsList = om.convertValue(invocationResult, List.class);
            result.getOutputData().put("result", resultAsList);
            result.setStatus(TaskResult.Status.COMPLETED);
            return result;

        } else if (invocationResult instanceof DynamicForkInput) {
            DynamicForkInput forkInput = (DynamicForkInput) invocationResult;
            List<com.netflix.conductor.sdk.workflow.def.tasks.Task<?>> tasks = forkInput.getTasks();
            List<WorkflowTask> workflowTasks = new ArrayList<>();
            for (com.netflix.conductor.sdk.workflow.def.tasks.Task<?> sdkTask : tasks) {
                workflowTasks.addAll(sdkTask.getWorkflowDefTasks());
            }
            result.getOutputData().put(DynamicFork.FORK_TASK_PARAM, workflowTasks);
            result.getOutputData().put(DynamicFork.FORK_TASK_INPUT_PARAM, forkInput.getInputs());
            result.setStatus(TaskResult.Status.COMPLETED);
            return result;

        } else {
            // an object spreads into the output; anything else (an enum, a date, an array) is one value
            Object plain = om.convertValue(invocationResult, Object.class);
            if (plain instanceof Map) {
                result.getOutputData().putAll((Map) plain);
            } else {
                result.getOutputData().put("result", plain);
            }
            result.setStatus(TaskResult.Status.COMPLETED);
            return result;
        }
    }

    public void setPollingInterval(int pollingInterval) {
        this.pollingInterval = pollingInterval;
    }

    /**
     * The worker id this worker polls under and puts on the results it sends: for several worker
     * processes on one machine, which the host name alone cannot tell apart. Null or blank keeps
     * the host name.
     */
    public void setIdentity(String identity) {
        this.identity = identity == null || identity.isBlank() ? null : identity;
    }

    @Override
    public String getIdentity() {
        return identity != null ? identity : Worker.super.getIdentity();
    }

    @Override
    public int getPollingInterval() {
        return pollingInterval;
    }

}
