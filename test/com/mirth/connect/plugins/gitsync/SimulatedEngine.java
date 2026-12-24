/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mirth.connect.donkey.model.channel.DebugOptions;
import com.mirth.connect.donkey.model.channel.DeployedState;
import com.mirth.connect.donkey.server.channel.Channel;
import com.mirth.connect.model.InvalidChannel;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.plugins.ChannelPlugin;
import com.mirth.connect.server.channel.ChannelFuture;
import com.mirth.connect.server.channel.ChannelTask;
import com.mirth.connect.server.channel.ChannelTaskHandler;
import com.mirth.connect.server.channel.LoggingTaskHandler;
import com.mirth.connect.server.controllers.ChannelController;
import com.mirth.connect.server.controllers.DonkeyEngineController;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The engine's own deployChannels, with its order of undeployments, dependencies and errors. Only
 * the deployment of one channel is simulated. It has the steps of the engine's doDeploy, in the
 * engine's order: deploy script, plugin hook, onDeploy, start.
 */
class SimulatedEngine extends DonkeyEngineController {

    /** Where the deployment of a channel fails. */
    enum Fault {
        DEPLOY_SCRIPT,
        ON_DEPLOY,
        START
    }

    final Map<String, Channel> running = new TreeMap<>();
    final Map<String, Fault> faults = new TreeMap<>();
    private ChannelPlugin plugin;

    /** Makes the engine work for one server. */
    void use(ChannelController controller, ChannelPlugin hooks) {
        channelController = controller;
        plugin = hooks;
    }

    /** Returns the channels that are deployed and started, with their revision. */
    Map<String, Integer> started() {
        Map<String, Integer> started = new TreeMap<>();
        running.forEach((id, channel) -> {
            if (channel.getCurrentState() == DeployedState.STARTED) {
                started.put(id, channel.getRevision());
            }
        });
        return started;
    }

    void setState(String id, DeployedState state) {
        Channel channel = running.get(id);
        when(channel.getCurrentState()).thenReturn(state);
    }

    @Override
    protected ChannelController getChannelController() {
        return null;
    }

    @Override
    public boolean isDeployed(String channelId) {
        return running.containsKey(channelId);
    }

    @Override
    public Set<String> getDeployedIds() {
        return new HashSet<>(running.keySet());
    }

    @Override
    public Channel getDeployedChannel(String channelId) {
        return running.get(channelId);
    }

    @Override
    public synchronized List<ChannelFuture> submitTasks(
            List<ChannelTask> tasks, ChannelTaskHandler handler) {
        for (ChannelTask task : tasks) {
            task.setHandler(handler == null ? new LoggingTaskHandler() : handler);
            try {
                task.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return new ArrayList<>();
    }

    @Override
    protected DeployTask createDeployTask(String id, DeployedState initialState,
            Set<Integer> connectors, ServerEventContext context, DebugOptions debug) {
        return new DeployTask(id, initialState, connectors, context, debug) {
            @Override
            protected Channel doDeploy(com.mirth.connect.model.Channel model) throws Exception {
                if (model == null || model instanceof InvalidChannel || !checkEnabled(model)
                        || isDeployed(id)) {
                    return null;
                }
                Fault fault = faults.get(id);
                if (fault == Fault.DEPLOY_SCRIPT) {
                    throw new Exception("script error");
                }
                plugin.deploy(model, context);
                if (fault == Fault.ON_DEPLOY) {
                    throw new Exception("not deployable");
                }
                DeployedState initial = model.getProperties().getInitialState();
                int revision = model.getRevision();
                Channel channel = mock(Channel.class);
                when(channel.getRevision()).thenReturn(revision);
                when(channel.getInitialState()).thenReturn(initial);
                when(channel.getCurrentState())
                        .thenReturn(fault == Fault.START ? DeployedState.STOPPED : initial);
                running.put(id, channel);
                if (fault == Fault.START) {
                    throw new Exception("port in use");
                }
                return channel;
            }
        };
    }

    @Override
    protected UndeployTask createUndeployTask(String id, String script,
            ServerEventContext context, com.mirth.connect.model.Channel model) {
        return new UndeployTask(id, script, context, model) {
            @Override
            public Void execute() {
                running.remove(id);
                return null;
            }
        };
    }

    void undeploy(String... ids) {
        running.keySet().removeAll(new HashSet<>(List.of(ids)));
    }
}
