package com.tomatolive.auth;

import java.util.UUID;

public record AuthPrincipal(UUID actorId, Role role) {}
