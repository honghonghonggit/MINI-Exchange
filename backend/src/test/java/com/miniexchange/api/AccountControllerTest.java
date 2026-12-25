package com.miniexchange.api;

import com.miniexchange.engine.AccountState;
import com.miniexchange.service.AccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(AccountController.class)
class AccountControllerTest {

    @Autowired MockMvc mockMvc;
    @MockBean AccountService accountService;

    @Test
    void 잔고는_묶인_몫을_뺀_값도_함께_보여준다() throws Exception {
        when(accountService.find(1)).thenReturn(Optional.of(new AccountState(1, "홍 길동", 100, 30, 10, 4)));
        mockMvc.perform(get("/accounts/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cash").value(100))
                .andExpect(jsonPath("$.availableCash").value(70))
                .andExpect(jsonPath("$.availableShares").value(6));
        when(accountService.find(2)).thenReturn(Optional.empty());
        mockMvc.perform(get("/accounts/2")).andExpect(status().isNotFound());
    }

    @Test
    void DB가_저장하지_못하는_문자는_접수_전에_막는다() throws Exception {
        for (String bad : new String[]{"a\\u0000b", "\\ud800", "a\\nb"}) {
            mockMvc.perform(post("/accounts").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + bad + "\"}"))
                    .andExpect(status().isBadRequest());
        }
        verify(accountService, never()).open(any());
        when(accountService.open("홍 길동-1")).thenReturn(new AccountState(1, "홍 길동-1", 1, 0, 1, 0));
        mockMvc.perform(post("/accounts").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"홍 길동-1\"}"))
                .andExpect(status().isCreated());
    }
}
