# This is an automatically generated file, please do not change
# gen by protobuf_to_pydantic[v0.3.3.1](https://github.com/so1n/protobuf_to_pydantic)
# Protobuf Version: 7.36.2 
# Pydantic Version: 2.14.4 
from datetime import datetime
from google.protobuf.message import Message  # type: ignore
from pydantic import BaseModel
from pydantic import Field
import typing


class SubmitOrderResponse(BaseModel):
    """
     PUT /api/v1/commerce-app/orders/{order_id} (request body: acme.enablements CommerceOrderEvent)
    """

    order_id: str = Field(default="")
    status: str = Field(default="")
    created_at: datetime = Field(default_factory=datetime.now)

class MakePaymentResponse(BaseModel):
    """
     POST /api/v1/payments-app/orders (request body: acme.enablements PaymentEvent)
    """

    order_id: str = Field(default="")
    status: str = Field(default="")
    processed_at: datetime = Field(default_factory=datetime.now)

class ListOrdersRequest(BaseModel):
    """
     GET /api/v1/commerce-app/orders
    """

    customer_id: str = Field(default="")
    page_size: int = Field(default=0)
    page_token: str = Field(default="")

class OrderSummary(BaseModel):
    order_id: str = Field(default="")
    customer_id: str = Field(default="")
    status: str = Field(default="")
    total_amount_cents: int = Field(default=0)
    created_at: datetime = Field(default_factory=datetime.now)

class ListOrdersResponse(BaseModel):
    orders: typing.List[OrderSummary] = Field(default_factory=list)
    next_page_token: str = Field(default="")

class ListProductsRequest(BaseModel):
    """
     GET /api/v1/commerce-app/clothing
    """

    limit: int = Field(default=0)

class Product(BaseModel):
    item_id: str = Field(default="")
    name: str = Field(default="")
    description: str = Field(default="")
    price_cents: int = Field(default=0)
    image_url: str = Field(default="")

class ListProductsResponse(BaseModel):
    items: typing.List[Product] = Field(default_factory=list)
