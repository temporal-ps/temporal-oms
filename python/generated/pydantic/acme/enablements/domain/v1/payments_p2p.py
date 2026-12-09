# This is an automatically generated file, please do not change
# gen by protobuf_to_pydantic[v0.3.3.1](https://github.com/so1n/protobuf_to_pydantic)
# Protobuf Version: 7.36.2 
# Pydantic Version: 2.14.4 
from datetime import datetime
from google.protobuf.message import Message  # type: ignore
from pydantic import BaseModel
from pydantic import Field
import typing


class PaymentChargeState(BaseModel):
    charge_id: str = Field(default="")
    order_id: str = Field(default="")
    customer_id: str = Field(default="")
    amount_cents: int = Field(default=0)
    card_last_four: str = Field(default="")
    status: str = Field(default="")
    decline_reason: str = Field(default="")
    authorized_at: datetime = Field(default_factory=datetime.now)
    captured_at: typing.Optional[datetime] = Field(default_factory=datetime.now)

class PaymentEvent(BaseModel):
    """
     Event the Payments Processor publishes to webhook subscribers.
    """

    event_id: str = Field(default="")
    type: str = Field(default="")
    created: datetime = Field(default_factory=datetime.now)
    charge: PaymentChargeState = Field(default_factory=PaymentChargeState)

class CreateChargeRequest(BaseModel):
    order_id: str = Field(default="")
    customer_id: str = Field(default="")
    amount_cents: int = Field(default=0)
    card_number: str = Field(default="")

class CaptureChargeRequest(BaseModel):
    charge_id: str = Field(default="")

class VoidChargeRequest(BaseModel):
    charge_id: str = Field(default="")
