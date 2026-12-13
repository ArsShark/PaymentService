package com.innowise.paymentservice.service;

import com.innowise.paymentservice.dto.request.PaymentRequest;
import com.innowise.paymentservice.dto.response.PaymentResponse;
import com.innowise.paymentservice.dto.response.PaymentTotalResponse;
import com.innowise.paymentservice.entity.Payment;
import com.innowise.paymentservice.entity.PaymentStatus;
import com.innowise.paymentservice.exception.InvalidPeriodException;
import com.innowise.paymentservice.exception.OrderAlreadyPaidException;
import com.innowise.paymentservice.exception.PaymentNotFoundException;
import com.innowise.paymentservice.mapper.PaymentMapper;
import com.innowise.paymentservice.repository.PaymentFilter;
import com.innowise.paymentservice.repository.PaymentRepository;
import com.innowise.paymentservice.repository.PaymentTotal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

/**
 * Business logic of payments: accepting a payment and reading payments.
 *
 * <p>A payment is accepted here and completed later by {@link PaymentProcessor}: this class never
 * waits for the random number service and never touches Kafka, so a request is answered at once
 * whatever those two do. There is no {@code @Transactional} on purpose: the service writes one
 * document per request, which MongoDB stores atomically, and a transaction would need a replica
 * set.
 *
 * <p>Who may see a payment is decided here from the {@link Caller}: a payment of somebody else
 * is the same {@link PaymentNotFoundException} as a missing one.
 */
@Service
public class PaymentService {

  private static final Logger LOGGER = LoggerFactory.getLogger(PaymentService.class);

  private final PaymentRepository paymentRepository;
  private final PaymentMapper paymentMapper;
  private final Clock clock;

  public PaymentService(PaymentRepository paymentRepository, PaymentMapper paymentMapper,
    Clock clock) {
    this.paymentRepository = paymentRepository;
    this.paymentMapper = paymentMapper;
    this.clock = clock;
  }

  /**
   * Accepts a payment of an order and returns it with the status {@code PENDING}.
   *
   * <p>The payment is saved at once with the time of the clock. Its outcome comes later: the
   * random number service decides it (an even number is {@code SUCCESS}, an odd one
   * {@code FAILED}) and the event {@code PAYMENT_COMPLETED} for the Order Service follows, both
   * done by {@link PaymentProcessor}. The caller reads the outcome with {@code GET}.
   *
   * <p>An order that is already paid is refused at once (the same answer whatever happens later).
   * The check is not a guarantee: two requests can pass it together and both be accepted. The
   * unique index of the successful payments decides then, when the payments are completed: the
   * first {@code SUCCESS} wins and the other payment is {@code FAILED}.
   *
   * <p>The payer comes from the caller, never from the request. The service does not check the
   * order or the amount against the Order Service: the Order Service does it when it receives the
   * event.
   *
   * @throws NullPointerException if the caller has no profile id
   * @throws OrderAlreadyPaidException if the order already has a successful payment
   */
  public PaymentResponse create(Caller caller, PaymentRequest request) {
    Long payer = Objects.requireNonNull(caller.userId(), "a payment needs the id of its payer");
    long orderId = request.orderId();
    if (paymentRepository.hasSuccessfulPayment(orderId)) {
      LOGGER.info("Payment refused: order {} is already paid", orderId);
      throw new OrderAlreadyPaidException(orderId);
    }

    Payment payment = paymentMapper.toEntity(request, payer, PaymentStatus.PENDING,
      Instant.now(clock));
    Payment saved = paymentRepository.insert(payment);
    LOGGER.info("Accepted payment {} of order {} by user {}", saved.getId(), saved.getOrderId(),
      saved.getUserId());
    return paymentMapper.toResponse(saved);
  }

  /**
   * Returns a payment of the caller (an admin: any payment).
   *
   * @throws PaymentNotFoundException if there is no such payment or it belongs to somebody else
   */
  public PaymentResponse getById(String id, Caller caller) {
    return paymentRepository.findById(id)
      .filter(caller::canAccess)
      .map(paymentMapper::toResponse)
      .orElseThrow(PaymentNotFoundException::new);
  }

  /** Returns a page of the payments of every user that match the filter. For admins. */
  public Page<PaymentResponse> findAll(PaymentFilter filter, Pageable pageable) {
    return paymentRepository.findAll(filter, pageable).map(paymentMapper::toResponse);
  }

  /**
   * Returns a page of the payments of one user that match the filter; the payer of the filter is
   * replaced by {@code userId}, whatever the filter said. The user is a primitive {@code long}:
   * a missing payer would remove the condition and list the payments of everybody.
   */
  public Page<PaymentResponse> findOwn(long userId, PaymentFilter filter, Pageable pageable) {
    return findAll(filter.withUserId(userId), pageable);
  }

  /**
   * Adds up the successful payments of one user in {@code [from, before)}.
   *
   * @throws NullPointerException if a bound is {@code null}
   * @throws InvalidPeriodException if the period is empty or reversed, in milliseconds
   */
  public PaymentTotalResponse totalOfUser(long userId, Instant from, Instant before) {
    Period period = Period.of(from, before);
    PaymentTotal sum = paymentRepository.sumOfUser(userId, period.from(), period.before());
    return paymentMapper.toTotalResponse(sum, period.from(), period.before());
  }

  /**
   * Adds up the successful payments of all users in {@code [from, before)}. For admins.
   *
   * @throws NullPointerException if a bound is {@code null}
   * @throws InvalidPeriodException if the period is empty or reversed, in milliseconds
   */
  public PaymentTotalResponse totalOfAll(Instant from, Instant before) {
    Period period = Period.of(from, before);
    PaymentTotal sum = paymentRepository.sumOfAll(period.from(), period.before());
    return paymentMapper.toTotalResponse(sum, period.from(), period.before());
  }

  /**
   * A period of time with the bounds cut to milliseconds. The database keeps milliseconds, so two
   * bounds that differ only below a millisecond describe an empty period even though they are
   * not equal; the check is made after the cut, and the cut bounds are the ones that are counted
   * and reported.
   */
  private record Period(Instant from, Instant before) {

    static Period of(Instant from, Instant before) {
      Instant start = Objects.requireNonNull(from, "from").truncatedTo(ChronoUnit.MILLIS);
      Instant end = Objects.requireNonNull(before, "before").truncatedTo(ChronoUnit.MILLIS);
      if (!start.isBefore(end)) {
        throw new InvalidPeriodException();
      }
      return new Period(start, end);
    }
  }
}
