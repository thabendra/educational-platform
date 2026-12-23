# The two PostgreSQL 17 instances (PLT-10, A-22): sparta-core (account, video) and sparta-social (engagement, chat,
# notification). Multi-AZ, in the data subnets only, TLS forced, encrypted with the data key, 30 days of backups.
# Each service keeps its own database and users: the db-bootstrap Job (PLT-11) creates them.

resource "aws_db_subnet_group" "this" {
  name       = "sparta-data"
  subnet_ids = var.subnet_ids
}

resource "aws_db_parameter_group" "this" {
  name   = "sparta-postgres17"
  family = "postgres17"

  parameter {
    name  = "rds.force_ssl" # every connection uses TLS (§8.14 / NFR-SE-02)
    value = "1"
  }
  parameter {
    name         = "shared_preload_libraries"
    value        = "pg_stat_statements"
    apply_method = "pending-reboot" # a static parameter: AWS applies it on the next restart
  }
  parameter {
    name  = "log_min_duration_statement" # log statements slower than 1 s
    value = "1000"
  }
  parameter {
    name  = "timezone"
    value = "UTC"
  }
}

# Created before the instances: otherwise RDS creates them itself, unencrypted and kept forever.
resource "aws_cloudwatch_log_group" "postgresql" {
  for_each          = var.instances
  name              = "/aws/rds/instance/sparta-${each.key}/postgresql"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.logs_key_arn
}

resource "aws_db_instance" "this" {
  for_each = var.instances

  identifier     = "sparta-${each.key}"
  engine         = "postgres"
  engine_version = "17" # the major version; minor versions come with auto_minor_version_upgrade
  instance_class = var.instance_class

  allocated_storage     = var.storage_gb
  max_allocated_storage = var.max_storage_gb
  storage_type          = "gp3"
  storage_encrypted     = true
  kms_key_id            = var.data_key_arn

  multi_az               = true # a standby in the other zone; failover in about 1-2 minutes (NFR-RE-01)
  db_subnet_group_name   = aws_db_subnet_group.this.name
  vpc_security_group_ids = [var.security_group_id]
  publicly_accessible    = false
  parameter_group_name   = aws_db_parameter_group.this.name

  # The master user is only for the db-bootstrap Job. RDS keeps its password in Secrets Manager: never in our state.
  username                      = "sparta_admin"
  manage_master_user_password   = true
  master_user_secret_kms_key_id = var.data_key_arn

  backup_retention_period    = var.backup_retention_days
  backup_window              = "02:00-03:00"
  maintenance_window         = "sun:04:00-sun:05:00"
  auto_minor_version_upgrade = true
  copy_tags_to_snapshot      = true

  performance_insights_enabled          = true
  performance_insights_kms_key_id       = var.data_key_arn
  performance_insights_retention_period = 7
  enabled_cloudwatch_logs_exports       = ["postgresql"]

  deletion_protection       = true
  skip_final_snapshot       = false
  final_snapshot_identifier = "sparta-${each.key}-final"

  depends_on = [aws_cloudwatch_log_group.postgresql]

  lifecycle {
    prevent_destroy = true # deletion_protection stops AWS; this stops Terraform from even planning it
  }
}
