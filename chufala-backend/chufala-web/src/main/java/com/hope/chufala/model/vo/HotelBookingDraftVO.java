package com.hope.chufala.model.vo;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 助手可见的报价摘要，不返回可用于网页下单的签名或入住人资料。 */
public record HotelBookingDraftVO(String draftId, String hotelId, String roomTypeId, String roomType,
                                  LocalDate checkIn, LocalDate checkOut,
                                  int roomCount, BigDecimal totalPrice, long expiresAt) {}
