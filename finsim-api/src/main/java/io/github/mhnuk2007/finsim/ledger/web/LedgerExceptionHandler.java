package io.github.mhnuk2007.finsim.ledger.web;

import io.github.mhnuk2007.finsim.core.ApiErrorCode;
import io.github.mhnuk2007.finsim.ledger.LedgerExceptions.TransactionNotFoundException;
import io.github.mhnuk2007.finsim.ledger.LedgerExceptions.AccountNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(basePackageClasses = LedgerController.class)
public class LedgerExceptionHandler {

  public record ErrorResponse(String code, String message){}

  @ExceptionHandler({IllegalArgumentException.class, MethodArgumentTypeMismatchException.class})
  public ResponseEntity<ErrorResponse> invalidInputExceptions(Exception message){
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
      .body(new ErrorResponse(ApiErrorCode.INVALID_REQUEST.code(), message.getMessage()));
  }

  @ExceptionHandler({AccountNotFoundException.class,TransactionNotFoundException.class})
  public ResponseEntity<ErrorResponse> notFoundException(Exception message){
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
      .body(new ErrorResponse(ApiErrorCode.NOT_FOUND.code(), message.getMessage()));
  }
}
