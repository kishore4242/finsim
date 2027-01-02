package io.github.mhnuk2007.finsim.samples.bank;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Sends the ID of the ledger with every reply, errors included. */
@Component
class StoreIdFilter extends OncePerRequestFilter {

  private final BankService bank;

  StoreIdFilter(BankService bank) {
    this.bank = bank;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader("FinSim-Store-Id", bank.storeId());
    chain.doFilter(request, response);
  }
}
