package com.boxim.legal.support.exception;
import com.bx.implatform.exception.GlobalException;
public class ServiceException extends GlobalException {
    public ServiceException(String message) { super(message); }
    public ServiceException(String message, Integer code) { super(code, message); }
}
