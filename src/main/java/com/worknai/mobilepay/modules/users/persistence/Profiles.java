package com.worknai.mobilepay.modules.users.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.repository.Repository;

public interface Profiles extends Repository<CustomerProfile, UUID> {
    Optional<CustomerProfile> findById(UUID id);
}
