package com.plass.auth;

import java.util.UUID;

import com.plass.support.IntegrationTest;
import com.plass.support.TestDataFactory;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BCrypt reads at most 72 bytes. The limit is on UTF-8 bytes, so "æ" (2 bytes) counts double. The
 * passwords start with "Ab1" to satisfy the letter-and-digit rule, so the byte count is 3 + 2 per "æ".
 */
class PasswordByteLimitApiTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void aPasswordOfMoreThan72BytesIsRejectedOnRegisterEvenWhenItIsShortInCharacters() throws Exception {
        String password = "Ab1" + "æ".repeat(37); // 40 characters, 77 bytes

        register(password)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.password").exists())
                .andExpect(jsonPath("$.errorCodes.password").value("MaxUtf8Bytes"));
    }

    @Test
    void aPasswordOf73BytesIsRejectedOnRegister() throws Exception {
        register("Ab1" + "æ".repeat(35)) // 3 + 70 = 73 bytes
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCodes.password").value("MaxUtf8Bytes"));
    }

    @Test
    void aPasswordOfExactly72BytesIsAcceptedAndTheUserCanLogInWithIt() throws Exception {
        String password = "Ab12" + "æ".repeat(34); // 4 + 68 = 72 bytes, 38 characters
        String email = "bytes-" + UUID.randomUUID() + "@test.dev";

        register(email, password).andExpect(status().isCreated());

        login(email, password).andExpect(status().isOk()).andExpect(jsonPath("$.token").isNotEmpty());
    }

    @Test
    void aLoginWithMoreThan72BytesAnswers400NotAnErrorOr401() throws Exception {
        User user = data.user();

        login(user.getEmail(), "æ".repeat(40)) // 40 characters, 80 bytes
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errorCodes.password").value("MaxUtf8Bytes"));
    }

    @Test
    void anOverlongLoginDoesNotCountTowardsTheLoginThrottle() throws Exception {
        User user = data.user();

        for (int i = 0; i < 6; i++) {
            login(user.getEmail(), "æ".repeat(40)).andExpect(status().isBadRequest());
        }
        for (int i = 0; i < 5; i++) {
            login(user.getEmail(), "wrong-" + i).andExpect(status().isUnauthorized());
        }

        login(user.getEmail(), TestDataFactory.PASSWORD).andExpect(status().isTooManyRequests());
    }

    private ResultActions register(String password) throws Exception {
        return register("bytes-" + UUID.randomUUID() + "@test.dev", password);
    }

    private ResultActions register(String email, String password) throws Exception {
        return mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"fullName\": \"Bytes\", \"email\": \"%s\", \"password\": \"%s\"}".formatted(email, password)));
    }

    private ResultActions login(String email, String password) throws Exception {
        return mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"%s\", \"password\": \"%s\"}".formatted(email, password)));
    }
}
