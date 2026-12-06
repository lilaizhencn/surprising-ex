package com.surprising.gateway.provider.auth.model;

import com.surprising.gateway.provider.auth.model.AuthModels.*;

public sealed interface LoginResult
        permits AuthResponse, LoginVerificationModels.ChallengeResponse {}
