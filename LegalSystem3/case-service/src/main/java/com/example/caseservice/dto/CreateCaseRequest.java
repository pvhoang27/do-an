package com.example.caseservice.dto;

import com.example.caseservice.entity.CaseStatus;
import lombok.Data;

@Data
public class CreateCaseRequest {
    private String title;
    private String description;
    private Long clientId;
    private CaseStatus status; // Support updating status
    // lawyerId sẽ được lấy từ Token của người đang đăng nhập (là luật sư)
}