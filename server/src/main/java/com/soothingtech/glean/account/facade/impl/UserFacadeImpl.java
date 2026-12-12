package com.soothingtech.glean.account.facade.impl;

import com.soothingtech.glean.account.domain.AppUserRepository;
import com.soothingtech.glean.account.facade.UserFacade;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
public class UserFacadeImpl implements UserFacade {

    private final AppUserRepository users;

    public UserFacadeImpl(AppUserRepository users) {
        this.users = users;
    }

    @Override
    public Optional<UUID> findUserIdByPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return Optional.empty();
        }
        return users.findByPhone(phone.trim()).map(user -> user.getId());
    }

    @Override
    public Optional<String> findPhoneByUserId(UUID userId) {
        if (userId == null) {
            return Optional.empty();
        }
        return users.findById(userId).map(user -> user.getPhone());
    }
}
