package com.innowise.paymentservice.repository;

import com.innowise.paymentservice.entity.Payment;
import com.innowise.paymentservice.entity.PaymentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/**
 * The operations of {@link PaymentRepository} that Spring Data cannot derive from a method name.
 * They are implemented by {@link PaymentQueriesImpl} on top of {@code MongoTemplate}.
 */
public interface PaymentQueries {

  /**
   * Saves a new payment and returns it with the generated id.
   *
   * <p>This is an insert, never a replace: a payment is a record of what happened and does not
   * change afterwards. A payment that already has an id is refused by MongoDB (duplicate
   * {@code _id}) and nothing is overwritten.
   *
   * <p>The unique index {@code uq_payments_order_id_success} allows one successful payment per
   * order. The second one is refused by the database itself, which is the only check that holds
   * when two requests arrive at the same moment; the caller gets a
   * {@link org.springframework.dao.DuplicateKeyException}, and
   * {@link com.innowise.paymentservice.exception.ViolatedIndex#nameOf(Throwable)} tells which index
   * it was.
   *
   * @param payment the payment to save, not saved before
   * @return the saved payment
   * @throws org.springframework.dao.DuplicateKeyException if a unique index already holds the key
   */
  Payment insert(Payment payment);

  /**
   * Finds a page of the payments that match the filter.
   *
   * <p>The order of the list is always deterministic: the sort of the request is used, and the
   * id is appended as the last sort key when the request does not sort by it. Without a unique
   * last key MongoDB may return rows with equal values in a different order for every page, so
   * pages could overlap or skip payments. The names in the sort are the properties of
   * {@link Payment} ({@code timestamp}, {@code paymentAmount}, {@code orderId}, {@code userId},
   * {@code status}, {@code id}); which of them a client may use is decided by the controller.
   *
   * <p>Sorting by the id after another key cannot be served by an index alone, so MongoDB sorts
   * the matching payments in memory; a list without any filter reads the whole collection. The
   * filtered lists use the indexes of the collection (see the tests of the query plans).
   *
   * @param filter   the conditions, {@link PaymentFilter#any()} for none
   * @param pageable the page and the sort; must be paged
   * @return the page, with the total number of matching payments
   * @throws IllegalArgumentException if {@code pageable} is not paged
   */
  Page<Payment> findAll(PaymentFilter filter, Pageable pageable);

  /**
   * Tells whether an order already has a payment with the status {@code SUCCESS}.
   *
   * <p>The service asks before it calls the random number service: an order that is paid is
   * refused at once, always in the same way, whatever number the service would have returned
   * (a second payment that would come out {@code FAILED} is not stopped by the unique index,
   * which covers only {@code SUCCESS}). The answer is not a guarantee: two requests that arrive
   * together can both get {@code false}. The unique index decides then, see {@link #insert}.
   *
   * @param orderId the id of the order
   * @return {@code true} if a successful payment of the order exists
   */
  boolean hasSuccessfulPayment(long orderId);

  /**
   * Gives a pending payment its final status, once. The update is conditional ({@code status} is
   * still {@code PENDING}) and atomic, so a payment is completed by one caller only; the others
   * get an empty result. The same update marks the event as not sent yet
   * ({@code event_published = false}), so the status and the outbox flag change together in one
   * document, which MongoDB writes atomically (no transaction is needed).
   *
   * <p>A {@code SUCCESS} for an order that already has one is refused by the unique index
   * {@code uq_payments_order_id_success}: the caller gets a
   * {@link org.springframework.dao.DuplicateKeyException} and the payment stays pending.
   *
   * @param id          the id of the payment
   * @param status      the final status, {@code SUCCESS} or {@code FAILED}
   * @param completedAt when the payment was completed; milliseconds only
   * @return the completed payment, or empty if there is no pending payment with this id
   * @throws IllegalArgumentException if {@code status} is {@code PENDING}
   * @throws org.springframework.dao.DuplicateKeyException if the order has a successful payment
   */
  Optional<Payment> complete(String id, PaymentStatus status, Instant completedAt);

  /**
   * Finds the oldest pending payments, oldest first (the id breaks a tie).
   *
   * @param limit how many at most
   * @return the payments; empty if none waits
   */
  List<Payment> findPending(int limit);

  /**
   * Finds the oldest completed payments whose event is not sent yet, oldest first. A payment
   * made before the outbox flag existed has no flag and is never returned.
   *
   * @param limit how many at most
   * @return the payments; empty if every event is sent
   */
  List<Payment> findUnpublished(int limit);

  /**
   * Marks the event of a payment as sent. The update is conditional too: only a payment whose
   * flag is {@code false} changes, so a second call (another instance, a retry) changes nothing.
   *
   * @param id the id of the payment
   * @return {@code true} if this call changed the flag
   */
  boolean markPublished(String id);

  /**
   * Adds up the successful payments of one user in a period.
   *
   * <p>Only payments with the status {@code SUCCESS} count: a declined payment moved no money.
   * The period is half-open, {@code [from, before)}: a payment made exactly at {@code from} is in,
   * one made exactly at {@code before} is not, so periods placed one after another neither
   * overlap nor leave a gap. MongoDB keeps milliseconds, so the bounds lose anything finer. An
   * empty or reversed period gives zero.
   *
   * <p>The user is a primitive {@code long} on purpose: a {@code null} that means "everybody"
   * would show a user the total of all users. The total of all users is {@link #sumOfAll}.
   *
   * @param userId the payer
   * @param from   the start of the period, inclusive
   * @param before the end of the period, exclusive
   * @return the total and the number of payments; {@code 0.00} and 0 when there are none
   */
  PaymentTotal sumOfUser(long userId, Instant from, Instant before);

  /**
   * Adds up the successful payments of all users in a period. The same rules as
   * {@link #sumOfUser}; meant for the administrator.
   *
   * @param from   the start of the period, inclusive
   * @param before the end of the period, exclusive
   * @return the total and the number of payments; {@code 0.00} and 0 when there are none
   */
  PaymentTotal sumOfAll(Instant from, Instant before);
}
