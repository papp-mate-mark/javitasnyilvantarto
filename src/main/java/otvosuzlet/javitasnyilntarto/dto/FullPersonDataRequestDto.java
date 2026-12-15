package otvosuzlet.javitasnyilntarto.dto;

import java.util.List;

import lombok.Data;
import otvosuzlet.javitasnyilntarto.model.FullJobGroupRequestDto;

@Data
public class FullPersonDataRequestDto {
    private Integer id;
    private String name;
    private String phone;
    private String address;
    private List<FullJobGroupRequestDto> jobGroups;
}
