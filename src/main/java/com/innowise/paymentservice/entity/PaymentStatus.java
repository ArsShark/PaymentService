package com.innowise.paymentservice.entity;

/**
 * The state of a payment. It is stored as its name and listed in the validator of the
 * collection (the change units of the package {@code migration}); a new value needs a new unit.
 *
 * <p>A payment is {@code PENDING} from the moment it is accepted until the random number service
 * has answered; then it is {@code SUCCESS} or {@code FAILED} for ever.
 */
public enum PaymentStatus {

  /** The payment is accepted and saved; its outcome is not known yet. */
  PENDING,

  /** The payment went through; the order can be marked as paid. */
  SUCCESS,

  /** The payment was declined; the order stays payable. */
  FAILED
}
