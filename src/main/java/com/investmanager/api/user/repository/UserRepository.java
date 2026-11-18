package com.investmanager.api.user.repository;

import com.investmanager.api.user.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByEmail(String email);
    @org.springframework.data.jpa.repository.Query("select u from User u where lower(trim(u.email)) = :email")
    Optional<User> findByNormalizedEmail(@org.springframework.data.repository.query.Param("email") String email);
    Optional<User> findByGoogleSubject(String googleSubject);
}
