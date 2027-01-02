package io.github.mhnuk2007.finsim.samples.atm;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Sends the ID of the dispense records with every reply, errors included. A reply about a dispense
 * gets the ID that {@link AtmService} read together with it.
 */
@Component
class StoreIdFilter extends OncePerRequestFilter {

  static final String HEADER = "FinSim-Store-Id";

  private final AtmService atm;

  StoreIdFilter(AtmService atm) {
    this.atm = atm;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader(HEADER, atm.storeId());
    chain.doFilter(request, response);
  }
}
