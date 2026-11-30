# encoding: utf-8
require_relative '../spec_helper'
require "logstash/filters/pubsub-postgresql-guardium"
require "json"

describe LogStash::Filters::PubsubPostgresqlGuardium do
  let(:plugin) { described_class.new({}) }

  before(:each) { plugin.register }

  def resource_for(database_id)
    {
      "type" => "cloudsql_database",
      "labels" => {
        "database_id" => database_id,
        "project_id" => "test-project-id",
        "region" => "us-central"
      }
    }
  end

  def postgres_log_event(database_id, pid)
    LogStash::Event.new(
      "logName" => "projects/test-project-id/logs/cloudsql.googleapis.com%2Fpostgres.log",
      "resource" => resource_for(database_id),
      "severity" => "INFO",
      "textPayload" => "2025-10-08 22:25:18.841 UTC [#{pid}]: [3-1] db=postgres,user=postgres,host=[local] STATEMENT:  SELECT 1;",
      "timestamp" => "2025-10-08T22:25:18.842806Z"
    )
  end

  def pgaudit_event(database_id, pid)
    LogStash::Event.new(
      "logName" => "projects/test-project-id/logs/cloudaudit.googleapis.com%2Fdata_access",
      "resource" => resource_for(database_id),
      "severity" => "INFO",
      "protoPayload" => {
        "request" => {
          "statement" => "SELECT 1",
          "databaseSessionId" => pid,
          "database" => "postgres",
          "user" => "postgres"
        }
      },
      "timestamp" => "2025-10-08T22:25:18.842806Z"
    )
  end

  def guard_record(event)
    plugin.filter(event)
    expect(event.cancelled?).to be(false)
    JSON.parse(event.get("GuardRecord"))
  end

  describe "postgres.log records" do
    it "prefixes the session ID with the instance's database_id" do
      record = guard_record(postgres_log_event("test-project-id:instance-a", "5237"))

      expect(record["sessionId"]).to eq("test-project-id:instance-a:5237")
      expect(record["accessor"]["serverHostName"]).to eq("us-central:test-project-id:instance-a")
      expect(record["data"]["originalSqlCommand"].strip).to eq("SELECT 1;")
    end

    it "gives the same PID on different instances different session IDs" do
      a = guard_record(postgres_log_event("test-project-id:instance-a", "5237"))
      b = guard_record(postgres_log_event("test-project-id:instance-b", "5237"))

      expect(a["sessionId"]).not_to eq(b["sessionId"])
    end
  end

  describe "data_access (pgAudit) records" do
    it "prefixes a numeric databaseSessionId with the instance's database_id" do
      record = guard_record(pgaudit_event("test-project-id:instance-a", 5237))

      expect(record["sessionId"]).to eq("test-project-id:instance-a:5237")
    end

    it "gives the same PID on different instances different session IDs" do
      a = guard_record(pgaudit_event("test-project-id:instance-a", "5237"))
      b = guard_record(pgaudit_event("test-project-id:instance-b", "5237"))

      expect(a["sessionId"]).not_to eq(b["sessionId"])
    end
  end

  it "keeps postgres.log and pgAudit records of one backend in the same session" do
    from_log = guard_record(postgres_log_event("test-project-id:instance-a", "5237"))
    from_audit = guard_record(pgaudit_event("test-project-id:instance-a", 5237))

    expect(from_log["sessionId"]).to eq(from_audit["sessionId"])
  end
end
