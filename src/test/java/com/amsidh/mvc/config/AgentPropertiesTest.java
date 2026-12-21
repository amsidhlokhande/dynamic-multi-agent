package com.amsidh.mvc.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.UrlResource;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentPropertiesTest {

    @Test
    void agentSpec_acceptsValidClasspathPrompt() {
        ClassPathResource prompt = new ClassPathResource("prompts/agent-user.txt");
        assertThatCode(() -> new AgentProperties.AgentSpec(prompt, prompt))
                .doesNotThrowAnyException();
    }

    @Test
    void agentSpec_rejectsNonClasspathResources() throws Exception {
        ClassPathResource valid = new ClassPathResource("prompts/agent-user.txt");
        ByteArrayResource inMemory = new ByteArrayResource("prompt".getBytes(StandardCharsets.UTF_8));
        FileSystemResource file = new FileSystemResource("/etc/passwd");
        UrlResource url = new UrlResource(URI.create("http://169.254.169.254/latest/meta-data/"));

        assertThatThrownBy(() -> new AgentProperties.AgentSpec(inMemory, valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("classpath:");
        assertThatThrownBy(() -> new AgentProperties.AgentSpec(file, valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("classpath:");
        assertThatThrownBy(() -> new AgentProperties.AgentSpec(valid, url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("classpath:");
    }

    @Test
    void agentSpec_rejectsClasspathTraversalNullBytesAndOutsidePromptsDir() {
        ClassPathResource valid = new ClassPathResource("prompts/agent-user.txt");
        ClassPathResource traversal = new ClassPathResource("prompts/../../secret.txt");
        ClassPathResource outsidePrompts = new ClassPathResource("application.yaml");
        ClassPathResource nullByte = new ClassPathResource("prompts/agent-user.txt\0.ignored");

        assertThatThrownBy(() -> new AgentProperties.AgentSpec(traversal, valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("traversal");
        assertThatThrownBy(() -> new AgentProperties.AgentSpec(outsidePrompts, valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("classpath:prompts/");
        assertThatThrownBy(() -> new AgentProperties.AgentSpec(nullByte, valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("traversal");
    }
}
