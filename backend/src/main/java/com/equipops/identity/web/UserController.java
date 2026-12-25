package com.equipops.identity.web;

import java.util.List;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.UserRepository;
import com.equipops.shared.web.ApiException;

@RestController
@RequestMapping("/api")
public class UserController {

    private static final String TECHNICIAN_ROLE = "technician";

    private final UserRepository userRepository;

    public UserController(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @GetMapping("/users")
    @PreAuthorize("hasAuthority('user:list_technicians')")
    public UserListResponse listUsers(@RequestParam(name = "role", required = false) String role) {
        if (!TECHNICIAN_ROLE.equals(role)) {
            throw ApiException.badRequest("仅支持 role=technician");
        }
        List<UserSummary> items = userRepository.findEnabledTechnicians().stream()
                .map(UserSummary::from)
                .toList();
        return new UserListResponse(items);
    }
}
