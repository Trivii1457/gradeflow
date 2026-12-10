package com.autograder.appapi;

import com.autograder.identity.AuthService;
import com.autograder.identity.Plan;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Arrays;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Public endpoints: organization signup and the plans the sales page shows. */
@RestController
public class OrganizationController {

    private final AuthService auth;

    public OrganizationController(AuthService auth) {
        this.auth = auth;
    }

    public record SignupRequest(@NotBlank @Size(max = 255) String organizationName, @NotBlank String slug,
                                @NotNull Plan plan, @Email @NotBlank String email,
                                @NotBlank @Size(min = 8, max = 72) String password,
                                @NotBlank @Size(max = 255) String fullName) { }

    public record PlanView(Plan code, int maxCourses) { }

    @PostMapping("/api/v1/organizations")
    public ResponseEntity<AuthController.AuthResponse> signup(@Valid @RequestBody SignupRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(AuthController.response(auth.signup(
                request.organizationName(), request.slug(), request.plan(), request.email(), request.password(),
                request.fullName())));
    }

    @GetMapping("/api/v1/public/plans")
    public List<PlanView> plans() {
        return Arrays.stream(Plan.values()).map(plan -> new PlanView(plan, plan.maxCourses())).toList();
    }
}
