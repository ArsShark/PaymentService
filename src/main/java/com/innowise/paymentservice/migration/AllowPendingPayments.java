package com.innowise.paymentservice.migration;

import io.mongock.api.annotations.ChangeUnit;
import io.mongock.api.annotations.Execution;
import io.mongock.api.annotations.RollbackExecution;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Lets a payment be {@code PENDING} and adds the two fields of its life: {@code completed_at}
 * (when it got its final status) and {@code event_published} (the outbox flag). Both are
 * optional, so every document written before this unit stays valid.
 *
 * <p>The unit replaces the validator of unit 001 with {@code collMod}; unit 001 itself is never
 * edited, because an applied unit must not change.
 */
@ChangeUnit(id = "allow-pending-payments", order = "003", author = "arsshark")
public class AllowPendingPayments {

  private static final Logger LOGGER = LoggerFactory.getLogger(AllowPendingPayments.class);

  private static final String VALIDATOR = """
    {
      "$jsonSchema": {
        "bsonType": "object",
        "required": ["order_id", "user_id", "status", "timestamp", "payment_amount"],
        "properties": {
          "order_id": { "bsonType": "long" },
          "user_id": { "bsonType": "long" },
          "status": { "bsonType": "string", "enum": ["PENDING", "SUCCESS", "FAILED"] },
          "timestamp": { "bsonType": "date" },
          "completed_at": { "bsonType": "date" },
          "event_published": { "bsonType": "bool" },
          "payment_amount": {
            "bsonType": "decimal",
            "minimum": 0,
            "exclusiveMinimum": true
          }
        }
      }
    }
    """;

  /**
   * Replaces the validator of the collection.
   *
   * @param mongoTemplate the template of the application; Mongock passes it in
   */
  @Execution
  public void execute(MongoTemplate mongoTemplate) {
    mongoTemplate.getDb().runCommand(new Document("collMod", CreatePaymentsCollection.COLLECTION)
      .append("validator", Document.parse(VALIDATOR))
      .append("validationLevel", "strict")
      .append("validationAction", "error"));
    LOGGER.info("The collection {} accepts pending payments", CreatePaymentsCollection.COLLECTION);
  }

  /** Nothing to undo: the old validator would refuse the new documents anyway. */
  @RollbackExecution
  public void rollback() {
    // The command is atomic.
  }
}
