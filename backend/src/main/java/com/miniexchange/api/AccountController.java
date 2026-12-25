package com.miniexchange.api;

import com.miniexchange.api.dto.AccountRequest;
import com.miniexchange.api.dto.AccountResponse;
import com.miniexchange.service.AccountService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class AccountController {

    private final AccountService accountService;

    @PostMapping("/accounts")
    public ResponseEntity<AccountResponse> open(@Valid @RequestBody AccountRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(AccountResponse.from(accountService.open(req.name())));
    }

    @GetMapping("/accounts/{id}")
    public ResponseEntity<AccountResponse> get(@PathVariable long id) {
        return ResponseEntity.of(accountService.find(id).map(AccountResponse::from));
    }
}
