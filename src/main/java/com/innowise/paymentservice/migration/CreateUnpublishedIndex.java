package com.innowise.paymentservice.migration;

import io.mongock.api.annotations.ChangeUnit;
import io.mongock.api.annotations.Execution;
import io.mongock.api.annotations.RollbackExecution;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Creates the index of the outbox: {@code idx_payments_unpublished} holds only the payments whose
 * {@code event_published} is {@code false}, oldest first, so finding the events that wait to be
 * sent never reads the whole collection. The index is partial: a payment leaves it when its
 * event is sent, so it stays small however many payments exist.
 */
@ChangeUnit(id = "create-unpublished-index", order = "004", author = "arsshark")
public class CreateUnpublishedIndex {

  private static final Logger LOGGER = LoggerFactory.getLogger(CreateUnpublishedIndex.class);

  private static final String COMMAND = """
    {
      "createIndexes": "payments",
      "indexes": [
        {
          "key": { "timestamp": 1 },
          "name": "idx_payments_unpublished",
          "partialFilterExpression": { "event_published": false }
        }
      ]
    }
    """;

  /**
   * Creates the index.
   *
   * @param mongoTemplate the template of the application; Mongock passes it in
   */
  @Execution
  public void execute(MongoTemplate mongoTemplate) {
    mongoTemplate.getDb().runCommand(Document.parse(COMMAND));
    LOGGER.info("The outbox index of the collection {} is in place",
      CreatePaymentsCollection.COLLECTION);
  }

  /** Nothing to undo: the index is harmless without the unit. */
  @RollbackExecution
  public void rollback() {
    // The command is idempotent.
  }
}
