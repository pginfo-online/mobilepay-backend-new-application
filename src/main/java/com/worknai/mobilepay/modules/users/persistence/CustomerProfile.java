package com.worknai.mobilepay.modules.users.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "customer_account")
public class CustomerProfile {
    @Id
    private UUID id;
    @Column(length = 254)
    private String email;
    @Column(length = 13)
    private String phone;
    @Column(name = "display_name", nullable = false, length = 80)
    private String displayName;
    @Column(nullable = false, length = 12)
    private String role;

    @Column(name = "email_verified_at")
    private java.time.Instant emailVerifiedAt;

    protected CustomerProfile() {}

    public UUID id() { return id; }
    public String phone() { return phone; }
    public String email() { return email; }
    public String displayName() { return displayName; }
    public String role() { return role; }
    public boolean emailVerified() { return emailVerifiedAt != null; }
}
