# Copyright 2020-2022 IBM Inc. All rights reserved
# SPDX-License-Identifier: Apache-2.0

# encoding: utf-8

require_relative '../spec_helper'
require 'logstash/filters/pubsub-mysql-guardium'
require 'json'

describe LogStash::Filters::PubsubMysql do
  let(:plugin) { described_class.new({}) }

  before(:each) { plugin.register }

  def resource_for(database_id)
    {
      "type" => "cloudsql_database",
      "labels" => {
        "database_id" => database_id,
        "project_id" => "my-project",
        "region" => "us-central1"
      }
    }
  end

  def data_access_event(database_id, thread_id)
    LogStash::Event.new(
      "message" => {
        "logName" => "projects/my-project/logs/cloudaudit.googleapis.com%2Fdata_access",
        "resource" => resource_for(database_id),
        "protoPayload" => {
          "serviceName" => "cloudsql.googleapis.com",
          "request" => {
            "objects" => [{ "db" => "testdb" }],
            "auditId" => "user123",
            "query" => "SELECT 1",
            "ip" => "192.168.1.100",
            "threadId" => thread_id,
            "user" => "dbuser",
            "status" => "successful"
          }
        },
        "timestamp" => "2023-07-15T12:49:36.123456Z"
      }.to_json
    )
  end

  def error_log_event(database_id, thread_id)
    LogStash::Event.new(
      "message" => {
        "logName" => "projects/my-project/logs/cloudsql.googleapis.com%2Fmysql.err",
        "resource" => resource_for(database_id),
        "textPayload" => "2023-07-15T12:50:36.123456Z #{thread_id} [Warning] [MY-010055] [Server] " \
                         "Access denied for user 'baduser'@'192.168.1.100' (using password: YES)",
        "timestamp" => "2023-07-15T12:50:36.123456Z"
      }.to_json
    )
  end

  def guard_record(event)
    plugin.filter(event)
    expect(event.cancelled?).to be(false)
    JSON.parse(event.get("GuardRecord"))
  end

  describe "data_access records" do
    it "prefixes the session ID with the instance's database_id" do
      record = guard_record(data_access_event("my-project:instance-a", "5237"))

      expect(record["sessionId"]).to start_with("my-project:instance-a:5237")
      expect(record["accessor"]["serverHostName"]).to eq("us-central1:my-project:instance-a")
      expect(record["data"]["originalSqlCommand"]).to eq("SELECT 1")
    end

    it "gives the same thread ID on different instances different session IDs" do
      a = guard_record(data_access_event("my-project:instance-a", "5237"))
      b = guard_record(data_access_event("my-project:instance-b", "5237"))

      expect(a["sessionId"]).not_to eq(b["sessionId"])
    end

    it "keeps the same session ID for the same thread on the same instance" do
      a = guard_record(data_access_event("my-project:instance-a", "5237"))
      b = guard_record(data_access_event("my-project:instance-a", "5237"))

      expect(a["sessionId"]).to eq(b["sessionId"])
    end
  end

  describe "mysql.err records" do
    it "prefixes the session ID with the instance's database_id" do
      record = guard_record(error_log_event("my-project:instance-a", "5237"))

      expect(record["sessionId"]).to eq("my-project:instance-a:5237")
      expect(record["exception"]["exceptionTypeId"]).to eq("LOGIN_FAILED")
    end

    it "gives the same thread ID on different instances different session IDs" do
      a = guard_record(error_log_event("my-project:instance-a", "5237"))
      b = guard_record(error_log_event("my-project:instance-b", "5237"))

      expect(a["sessionId"]).not_to eq(b["sessionId"])
    end
  end
end
