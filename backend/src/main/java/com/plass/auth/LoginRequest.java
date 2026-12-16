package com.plass.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record LoginRequest(@NotBlank @Size(max = 255) String email, @NotBlank @Size(max = 72) @MaxUtf8Bytes(72) String password) {
}
