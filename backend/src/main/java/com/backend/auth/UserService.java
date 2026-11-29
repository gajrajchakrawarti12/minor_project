package com.backend.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.backend.common.exception.InvalidCredentialException;
import com.backend.common.exception.UserAlreadyExistsException;

@Service
public class UserService implements UserDetailsService {

    @Autowired
    UserRepository userRepository;

    @Autowired
    JWTService jwtService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        UserEntity userEntity = userRepository.findByUsername(username);
        if (userEntity == null) {
            throw new UsernameNotFoundException("User not found");
        }
        String role = userEntity.getRole() != null ? userEntity.getRole().name() : UserRole.STUDENT.name();
        return new UserRequestModel(userEntity.getUsername(), userEntity.getPassword(), role);
    }

    public UserResponseModel saveUser(UserRequestModel user) {
        if (user.getUsername() == null || user.getUsername().isBlank()
                || user.getPassword() == null || user.getPassword().isBlank()) {
            throw new com.backend.common.exception.InvalidRequestException(
                    "Username and password are required");
        }

        String username = user.getUsername().trim();
        if (userRepository.existsByUsername(username)) {
            throw new UserAlreadyExistsException("Username already exists");
        }

        UserEntity userEntity = new UserEntity();
        userEntity.setUsername(username);
        userEntity.setPassword(passwordEncoder.encode(user.getPassword()));
        // Public signup must never allow a caller to assign privileged roles.
        userEntity.setRole(UserRole.STUDENT);

        // Do not translate every persistence failure into a duplicate-username
        // response. Database constraint failures are mapped centrally to 409;
        // unexpected persistence failures remain 500s and are logged.
        userRepository.save(userEntity);

        return new UserResponseModel(userEntity.getUsername(), userEntity.getRole().name());
    }

    public UserEntity getUserByUsername(String username) {
        UserEntity userEntity = userRepository.findByUsername(username);
        if (userEntity == null) {
            throw new UsernameNotFoundException("User not found");
        }
        return userEntity;
    }

    public String verifyUser(UserRequestModel user, AuthenticationManager authenticationManager) {
        if (user.getUsername() == null || user.getPassword() == null) {
            throw new InvalidCredentialException("Invalid credentials");
        }

        try {
            authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(user.getUsername(), user.getPassword()));
            return jwtService.generateToken(user.getUsername());
        } catch (BadCredentialsException | UsernameNotFoundException ex) {
            throw new InvalidCredentialException("Invalid credentials");
        }
    }
}
