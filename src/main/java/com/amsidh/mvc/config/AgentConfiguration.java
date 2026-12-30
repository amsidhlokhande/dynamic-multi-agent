package com.amsidh.mvc.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({AgentProperties.class, ApiSecurityProperties.class})
public class AgentConfiguration {

    @Bean(name = "tripAgentExecutor", destroyMethod = "close")
    ExecutorService tripAgentExecutor() {
        return Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("trip-agent-", 0).factory()
        );
    }

    @Bean("researchClient")
    ChatClient researchClient(ChatModel model, AgentProperties properties) {
        return buildClient(model, properties.research());
    }

    @Bean("budgetClient")
    ChatClient budgetClient(ChatModel model, AgentProperties properties) {
        return buildClient(model, properties.budget());
    }

    @Bean("itineraryClient")
    ChatClient itineraryClient(ChatModel model, AgentProperties properties) {
        return buildClient(model, properties.itinerary());
    }

    @Bean("reviewClient")
    ChatClient reviewClient(ChatModel model, AgentProperties properties) {
        return buildClient(model, properties.review());
    }

    @Bean("supervisorClient")
    ChatClient supervisorClient(ChatModel model, AgentProperties properties) {
        return buildClient(model, properties.supervisor());
    }

    private ChatClient buildClient(ChatModel model, AgentProperties.AgentSpec spec) {
        return ChatClient.builder(model)
                .defaultSystem(spec.systemPromptText())
                .build();
    }
}