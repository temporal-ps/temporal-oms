# This is an automatically generated file, please do not change
# gen by protobuf_to_pydantic[v0.3.3.1](https://github.com/so1n/protobuf_to_pydantic)
# Protobuf Version: 7.36.2 
# Pydantic Version: 2.14.4 
from datetime import datetime
from google.protobuf.message import Message  # type: ignore
from pydantic import BaseModel
from pydantic import Field
import typing


class Money(BaseModel):
    currency: str = Field(default="")
    units: int = Field(default=0)

class Coordinate(BaseModel):
    """
     Coordinate is a WGS-84 geographic position (longitude/latitude decimal degrees).
    """

    latitude: float = Field(default=0.0)
    longitude: float = Field(default=0.0)

class EasyPostAddress(BaseModel):
    """
     EasyPostAddress holds the EasyPost-specific fields populated after address verification.
 The id is used downstream to create EasyPost Shipments without re-verifying.
    """

    id: str = Field(default="")
    street1: str = Field(default="")
    street2: str = Field(default="")
    city: str = Field(default="")
    state: str = Field(default="")
    zip: str = Field(default="")
    country: str = Field(default="")
    residential: typing.Optional[bool] = Field(default=False)
    coordinate: typing.Optional[Coordinate] = Field(default_factory=Coordinate)
    timezone: str = Field(default="")
    company: str = Field(default="")

class EasyPostRate(BaseModel):
    rate_id: str = Field(default="")
    delivery_days: typing.Optional[int] = Field(default=0)
    delivery_date: typing.Optional[datetime] = Field(default_factory=datetime.now)
    delivery_date_guaranteed: bool = Field(default=False)

class EasyPostShipment(BaseModel):
    shipment_id: str = Field(default="")
    selected_rate: EasyPostRate = Field(default_factory=EasyPostRate)

class Address(BaseModel):
    easypost: typing.Optional[EasyPostAddress] = Field(default_factory=EasyPostAddress)

class Shipment(BaseModel):
    easypost: typing.Optional[EasyPostShipment] = Field(default_factory=EasyPostShipment)
# there are various rates on an easypost rate that could have been purchased
# but we only care about the actual one the customer paid
# it is an error to have this field populated but no easypost details provided
    paid_price: typing.Optional[Money] = Field(default_factory=Money)
    delivery_date: typing.Optional[datetime] = Field(default_factory=datetime.now)

class TimeRange(BaseModel):
    start: datetime = Field(default_factory=datetime.now)
    end: datetime = Field(default_factory=datetime.now)

class Pagination(BaseModel):
    page_size: int = Field(default=0)
    page_token: str = Field(default="")

class ErrorDetails(BaseModel):
    code: str = Field(default="")
    message: str = Field(default="")
    metadata: "typing.Dict[str, str]" = Field(default_factory=dict)
