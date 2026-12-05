package com.innowise.paymentservice.migration;

import io.mongock.api.annotations.ChangeUnit;
import io.mongock.api.annotations.Execution;
import io.mongock.api.annotations.RollbackExecution;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Creates the collection {@code payments} with its validator.
 *
 * <p>The validator is the schema of the collection: MongoDB itself rejects a document of another
 * shape (error code 121), whoever writes it. Field names follow the task (snake_case).
 * {@code order_id} and {@code user_id} are "long" (int64) because the ids of the Order and User
 * services are Java {@code Long}. {@code payment_amount} is "decimal" (Decimal128): a string or a
 * double cannot be summed exactly. The field {@code _class} that Spring Data adds is allowed on
 * purpose (no {@code additionalProperties}).
 *
 * <p>The unit is idempotent: a collection that already exists (it was created by the Liquibase
 * changelog that this unit replaced) only gets the same validator again. Applied units are never
 * edited: a change of the schema is a new unit.
 */
@ChangeUnit(id = "create-payments-collection", order = "001", author = "arsshark")
public class CreatePaymentsCollection {

  static final String COLLECTION = "payments";

  private static final Logger LOGGER = LoggerFactory.getLogger(CreatePaymentsCollection.class);

  private static final String VALIDATOR = """
    {
      "$jsonSchema": {
        "bsonType": "object",
        "required": ["order_id", "user_id", "status", "timestamp", "payment_amount"],
        "properties": {
          "order_id": { "bsonType": "long" },
          "user_id": { "bsonType": "long" },
          "status": { "bsonType": "string", "enum": ["SUCCESS", "FAILED"] },
          "timestamp": { "bsonType": "date" },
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
   * Creates the collection, or sets the validator of an existing one.
   *
   * @param mongoTemplate the template of the application; Mongock passes it in
   */
  @Execution
  public void execute(MongoTemplate mongoTemplate) {
    Document command = new Document()
      .append(mongoTemplate.collectionExists(COLLECTION) ? "collMod" : "create", COLLECTION)
      .append("validator", Document.parse(VALIDATOR))
      .append("validationLevel", "strict")
      .append("validationAction", "error");
    mongoTemplate.getDb().runCommand(command);
    LOGGER.info("The collection {} has its validator", COLLECTION);
  }

  /** Nothing to undo: a failed {@code create} leaves nothing behind. */
  @RollbackExecution
  public void rollback() {
    // The command is atomic.
  }
}
