# Copyright 2026 David Deuchert
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# logctl on an Azure Files share, mounted into each App Service app at /mnt/logaperture, where
# logctl --target appservice:<group>/<app> finds it (https://logaperture.org/deploy/app-service/).
# One share serves many apps. Terraform makes the share and the mount; fill-share.sh puts logctl
# into it. The app stands in for yours: add its storage_account block to your own app resources.

terraform {
  required_version = ">= 1.6"
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.0"
    }
  }
}

provider "azurerm" {
  features {}
  # The subscription comes from ARM_SUBSCRIPTION_ID, or az's current one.
}

variable "resource_group_name" {
  type        = string
  description = "The resource group of the storage account and the app."
}

variable "location" {
  type        = string
  description = "The Azure region, the same as the app's."
}

variable "service_plan_id" {
  type        = string
  description = "The id of the Linux App Service plan the app runs on."
}

variable "storage_account_name" {
  type        = string
  description = "A new storage account for the share: 3 to 24 lowercase letters and digits, unique in Azure."
}

variable "app_name" {
  type        = string
  description = "The app's name."
}

# --8<-- [start:share]
resource "azurerm_storage_account" "logaperture" {
  name                            = var.storage_account_name
  resource_group_name             = var.resource_group_name
  location                        = var.location
  account_tier                    = "Standard"
  account_replication_type        = "LRS"
  min_tls_version                 = "TLS1_2"
  allow_nested_items_to_be_public = false
}

resource "azurerm_storage_share" "logaperture" {
  name               = "logaperture"
  storage_account_id = azurerm_storage_account.logaperture.id
  quota              = 1 # GiB; logctl needs about 10 MB
}
# --8<-- [end:share]

resource "azurerm_linux_web_app" "app" {
  name                = var.app_name
  resource_group_name = var.resource_group_name
  location            = var.location
  service_plan_id     = var.service_plan_id
  https_only          = true

  site_config {
    application_stack {
      java_server         = "JAVA"
      java_server_version = "21"
      java_version        = "21"
    }
    app_command_line = "java -javaagent:/home/site/wwwroot/logaperture-agent.jar -Dlogaperture.home=/home/.logaperture -jar /home/site/wwwroot/app.jar"
  }

  # --8<-- [start:mount]
  storage_account {
    name         = "logaperture"
    type         = "AzureFiles"
    account_name = azurerm_storage_account.logaperture.name
    share_name   = azurerm_storage_share.logaperture.name
    access_key   = azurerm_storage_account.logaperture.primary_access_key
    mount_path   = "/mnt/logaperture"
  }
  # --8<-- [end:mount]
}

output "storage_account_name" {
  value = azurerm_storage_account.logaperture.name
}

output "share_name" {
  value = azurerm_storage_share.logaperture.name
}
