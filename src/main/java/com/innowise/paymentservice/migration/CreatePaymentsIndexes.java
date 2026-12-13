package com.innowise.paymentservice.migration;

import io.mongock.api.annotations.ChangeUnit;
import io.mongock.api.annotations.Execution;
import io.mongock.api.annotations.RollbackExecution;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Creates the indexes of the collection {@code payments} (names: {@code idx_} for plain,
 * {@code uq_} for unique).
 *
 * <ul>
 *   <li>{@code idx_payments_user_id_timestamp}: the payments of a user, newest first; the totals
 *       of a user;
 *   <li>{@code idx_payments_order_id_timestamp}: the payments of an order;
 *   <li>{@code idx_payments_status_timestamp}: the payments with a status; the totals of all
 *       users;
 *   <li>{@code uq_payments_order_id_success}: an order has at most ONE successful payment. The
 *       index is partial (only documents with status SUCCESS are in it), so any number of FAILED
 *       payments of the same order is allowed, and two parallel requests cannot both succeed:
 *       the second insert fails with the error code 11000 (duplicate key), decided by the
 *       database, not by a check in the code.
 * </ul>
 *
 * <p>{@code createIndexes} does nothing for an index that already exists with the same key and
 * options, so the unit is idempotent (the indexes may have been created by the Liquibase
 * changelog that this unit replaced).
 */
@ChangeUnit(id = "create-payments-indexes", order = "002", author = "arsshark")
public class CreatePaymentsIndexes {

  private static final Logger LOGGER = LoggerFactory.getLogger(CreatePaymentsIndexes.class);

  private static final String COMMAND = """
    {
      "createIndexes": "payments",
      "indexes": [
        {
          "key": { "user_id": 1, "timestamp": -1 },
          "name": "idx_payments_user_id_timestamp"
        },
        {
          "key": { "order_id": 1, "timestamp": -1 },
          "name": "idx_payments_order_id_timestamp"
        },
        {
          "key": { "status": 1, "timestamp": -1 },
          "name": "idx_payments_status_timestamp"
        },
        {
          "key": { "order_id": 1 },
          "name": "uq_payments_order_id_success",
          "unique": true,
          "partialFilterExpression": { "status": "SUCCESS" }
        }
      ]
    }
    """;

  /**
   * Creates the four indexes.
   *
   * @param mongoTemplate the template of the application; Mongock passes it in
   */
  @Execution
  public void execute(MongoTemplate mongoTemplate) {
    mongoTemplate.getDb().runCommand(Document.parse(COMMAND));
    LOGGER.info("The indexes of the collection {} are in place",
      CreatePaymentsCollection.COLLECTION);
  }

  /** Nothing to undo: the indexes are harmless without the unit. */
  @RollbackExecution
  public void rollback() {
    // The command is idempotent.
  }
}
