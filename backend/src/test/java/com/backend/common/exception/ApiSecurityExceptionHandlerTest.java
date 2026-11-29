package com.backend.common.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

class ApiSecurityExceptionHandlerTest {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final ApiSecurityExceptionHandler handler = new ApiSecurityExceptionHandler(objectMapper);

    @Test
    void writesStructuredJsonForUnauthenticatedRequests() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/timetables");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.commence(request, response, new BadCredentialsException("not exposed"));

        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertEquals(HttpStatus.UNAUTHORIZED.value(), response.getStatus());
        assertEquals(HttpStatus.UNAUTHORIZED.value(), body.get("status").asInt());
        assertEquals("/api/timetables", body.get("path").asText());
        assertTrue(body.get("message").asText().contains("Authentication"));
        assertTrue(body.get("timestamp").isTextual());
    }

    @Test
    void writesHelpfulJsonForCsrfRejections() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/signup");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.handle(request, response, new MissingCsrfTokenException("missing"));

        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertEquals(HttpStatus.FORBIDDEN.value(), response.getStatus());
        assertEquals(HttpStatus.FORBIDDEN.value(), body.get("status").asInt());
        assertEquals("/api/auth/signup", body.get("path").asText());
        assertTrue(body.get("message").asText().contains("CSRF"));
    }
}
